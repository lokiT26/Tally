package com.lokesh.tally.util

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

data class SavedStatementDraftSummary(
    val id: String,
    val fileName: String,
    val institutionName: String,
    val accountLast4: String,
    val detectedAccountKind: String,
    val dateRangeLabel: String,
    val totalRows: Int,
    val selectedRows: Int,
    val savedAtMillis: Long,
)

data class SavedStatementDraft(
    val id: String,
    val savedAtMillis: Long,
    val fileName: String,
    val prepared: PreparedStatementImport,
    val keepCurrentBalance: Boolean = false,
)

sealed class SaveDraftResult {
    data class Saved(val summary: SavedStatementDraftSummary) : SaveDraftResult()
    data class LimitReached(val existing: List<SavedStatementDraftSummary>) : SaveDraftResult()
}

/**
 * Stores up to [MAX_DRAFTS] partially-edited PDF statement reviews as private JSON files
 * inside `filesDir/statement_drafts/` (mirroring `ReceiptStorage`), keeping Room strictly at `version = 1`.
 */
object StatementDraftStorage {
    const val MAX_DRAFTS = 3
    private const val DIR_NAME = "statement_drafts"
    private const val SCHEMA_VERSION = 1
    private val storageMutex = Mutex()

    fun draftsDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    private fun draftFile(context: Context, draftId: String): File {
        val safe = draftId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(64).ifBlank { "draft" }
        return File(draftsDir(context), "draft_$safe.json")
    }

    private fun loadAllDraftsUnlocked(context: Context): List<SavedStatementDraft> {
        val dir = draftsDir(context)
        val files = dir.listFiles()?.filter { it.isFile && it.extension == "json" }.orEmpty()
        return files.mapNotNull { file ->
            runCatching {
                parseDraftFromJson(file.readText(Charsets.UTF_8))
            }.getOrNull()
        }.sortedByDescending { it.savedAtMillis }
    }

    private fun loadDraftUnlocked(context: Context, draftId: String): SavedStatementDraft? {
        val file = draftFile(context, draftId)
        if (!file.exists()) return null
        return runCatching {
            parseDraftFromJson(file.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    private fun deleteDraftUnlocked(context: Context, draftId: String): Boolean {
        val file = draftFile(context, draftId)
        return if (file.exists()) runCatching { file.delete() }.getOrDefault(false) else false
    }

    suspend fun loadAllDrafts(context: Context): List<SavedStatementDraft> = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            loadAllDraftsUnlocked(context)
        }
    }

    suspend fun listSummaries(context: Context): List<SavedStatementDraftSummary> = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            loadAllDraftsUnlocked(context).map { toSummary(it) }
        }
    }

    suspend fun loadDraft(context: Context, draftId: String): SavedStatementDraft? = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            loadDraftUnlocked(context, draftId)
        }
    }

    suspend fun saveDraft(
        context: Context,
        draft: SavedStatementDraft,
        overwriteDraftId: String? = null,
    ): SaveDraftResult = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            val cleanId = draft.id.ifBlank { UUID.randomUUID().toString().replace("-", "").take(16) }
            val normalized = draft.copy(
                id = cleanId,
                savedAtMillis = if (draft.savedAtMillis > 0L) draft.savedAtMillis else System.currentTimeMillis(),
            )
            val existing = loadAllDraftsUnlocked(context).map { toSummary(it) }
            val updatingExisting = existing.any { it.id == cleanId }
            val overwritingOther = !overwriteDraftId.isNullOrBlank() && existing.any { it.id == overwriteDraftId }

            if (!updatingExisting && !overwritingOther && existing.size >= MAX_DRAFTS) {
                return@withLock SaveDraftResult.LimitReached(existing)
            }

            if (!overwriteDraftId.isNullOrBlank() && overwriteDraftId != cleanId) {
                deleteDraftUnlocked(context, overwriteDraftId)
            }

            val target = draftFile(context, cleanId)
            val tmp = File(draftsDir(context), "${target.name}.tmp")
            val json = serializeDraftToJson(normalized)
            tmp.writeText(json, Charsets.UTF_8)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(json, Charsets.UTF_8)
                tmp.delete()
            }
            SaveDraftResult.Saved(toSummary(normalized))
        }
    }

    suspend fun deleteDraft(context: Context, draftId: String): Boolean = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            deleteDraftUnlocked(context, draftId)
        }
    }

    suspend fun deleteAndReturnDraft(context: Context, draftId: String): SavedStatementDraft? = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            loadDraftUnlocked(context, draftId).also {
                deleteDraftUnlocked(context, draftId)
            }
        }
    }

    suspend fun clearAllDrafts(context: Context) = withContext(Dispatchers.IO) {
        storageMutex.withLock {
            val dir = File(context.filesDir, DIR_NAME)
            if (dir.exists()) {
                dir.listFiles()?.forEach { runCatching { it.delete() } }
            }
        }
    }

    fun toSummary(draft: SavedStatementDraft): SavedStatementDraftSummary {
        val stmt = draft.prepared.statement
        val minDay = draft.prepared.fromEpochDay
            ?: stmt.statementStartEpochDay
            ?: stmt.rows.minOfOrNull { it.epochDay }
            ?: Dates.todayEpochDay()
        val maxDay = draft.prepared.toEpochDay
            ?: stmt.statementEndEpochDay
            ?: stmt.rows.maxOfOrNull { it.epochDay }
            ?: Dates.todayEpochDay()
        return SavedStatementDraftSummary(
            id = draft.id,
            fileName = draft.fileName,
            institutionName = stmt.institutionName,
            accountLast4 = stmt.accountLast4,
            detectedAccountKind = stmt.detectedAccountKind,
            dateRangeLabel = Dates.formatDateRange(minDay, maxDay),
            totalRows = draft.prepared.rows.size,
            selectedRows = draft.prepared.rows.count { it.selected },
            savedAtMillis = draft.savedAtMillis,
        )
    }

    // ---------- Pure Kotlin JSON Serialization (Zero Dependencies, Identical on Android & JVM Tests) ----------

    fun serializeDraftToJson(draft: SavedStatementDraft): String {
        val stmt = draft.prepared.statement
        val map = linkedMapOf<String, Any?>(
            "schemaVersion" to SCHEMA_VERSION,
            "id" to draft.id,
            "savedAtMillis" to draft.savedAtMillis,
            "fileName" to draft.fileName,
            "keepCurrentBalance" to draft.keepCurrentBalance,
            "matchedAccountId" to draft.prepared.matchedAccountId,
            "fromEpochDay" to draft.prepared.fromEpochDay,
            "toEpochDay" to draft.prepared.toEpochDay,
            "statement" to linkedMapOf<String, Any?>(
                "institutionName" to stmt.institutionName,
                "detectedAccountKind" to stmt.detectedAccountKind,
                "accountLast4" to stmt.accountLast4,
                "accountHolderName" to stmt.accountHolderName,
                "ifscCode" to stmt.ifscCode,
                "statementStartEpochDay" to stmt.statementStartEpochDay,
                "statementEndEpochDay" to stmt.statementEndEpochDay,
                "openingBalanceMinor" to stmt.openingBalanceMinor,
                "closingBalanceMinor" to stmt.closingBalanceMinor,
                "creditLimitMinor" to stmt.creditLimitMinor,
                "summaryDebitCount" to stmt.summaryDebitCount,
                "summaryDebitMinor" to stmt.summaryDebitMinor,
                "summaryCreditCount" to stmt.summaryCreditCount,
                "summaryCreditMinor" to stmt.summaryCreditMinor,
                "summaryVerified" to stmt.summaryVerified,
                "rows" to stmt.rows.map { serializeRawRowMap(it) },
            ),
            "rows" to draft.prepared.rows.map { r ->
                linkedMapOf<String, Any?>(
                    "rowIndex" to r.rowIndex,
                    "rawRow" to serializeRawRowMap(r.rawRow),
                    "selected" to r.selected,
                    "detectedType" to r.detectedType,
                    "suggestedTitle" to r.suggestedTitle,
                    "cleanCounterparty" to r.cleanCounterparty,
                    "vpaHandle" to r.vpaHandle,
                    "referenceId" to r.referenceId,
                    "accountId" to r.accountId,
                    "targetAccountId" to r.targetAccountId,
                    "suggestedCategoryId" to r.suggestedCategoryId,
                    "suggestedStreamId" to r.suggestedStreamId,
                    "suggestedInvestmentId" to r.suggestedInvestmentId,
                    "suggestedEmiLoanId" to r.suggestedEmiLoanId,
                    "suggestedPersonId" to r.suggestedPersonId,
                    "suggestedTimelineId" to r.suggestedTimelineId,
                    "splits" to r.splits.map { sp ->
                        linkedMapOf<String, Any?>(
                            "personId" to sp.personId,
                            "amountMinor" to sp.amountMinor,
                        )
                    },
                    "selfTransferInstitutionHint" to r.selfTransferInstitutionHint,
                    "duplicateStatus" to r.duplicateStatus.name,
                    "matchedExistingEntryId" to r.matchedExistingEntryId,
                    "matchedExistingTitle" to r.matchedExistingTitle,
                    "matchedExistingEpochDay" to r.matchedExistingEpochDay,
                )
            },
        )
        return buildString { writeJsonValue(this, map) }
    }

    @Suppress("UNCHECKED_CAST")
    fun parseDraftFromJson(raw: String): SavedStatementDraft? = runCatching {
        val root = MiniJsonParser(raw).parseRoot() as? Map<String, Any?> ?: return@runCatching null
        val id = (root["id"] as? String)?.trim().orEmpty()
        if (id.isEmpty()) return@runCatching null
        val savedAtMillis = root.optLongVal("savedAtMillis") ?: 0L
        val fileName = (root["fileName"] as? String) ?: "Statement.pdf"
        val keepCurrentBalance = (root["keepCurrentBalance"] as? Boolean) ?: false
        val matchedAccountId = root.optLongVal("matchedAccountId")
        val fromEpochDay = root.optLongVal("fromEpochDay")
        val toEpochDay = root.optLongVal("toEpochDay")

        val stmtObj = root["statement"] as? Map<String, Any?> ?: return@runCatching null
        val stmtRawRows = (stmtObj["rows"] as? List<Any?>).orEmpty().mapNotNull { item ->
            (item as? Map<String, Any?>)?.let { parseRawRowMap(it) }
        }
        val statement = ParsedPdfStatement(
            institutionName = (stmtObj["institutionName"] as? String).orEmpty(),
            detectedAccountKind = (stmtObj["detectedAccountKind"] as? String) ?: "BANK",
            accountLast4 = (stmtObj["accountLast4"] as? String).orEmpty(),
            accountHolderName = (stmtObj["accountHolderName"] as? String).orEmpty(),
            ifscCode = (stmtObj["ifscCode"] as? String).orEmpty(),
            statementStartEpochDay = stmtObj.optLongVal("statementStartEpochDay"),
            statementEndEpochDay = stmtObj.optLongVal("statementEndEpochDay"),
            openingBalanceMinor = stmtObj.optLongVal("openingBalanceMinor"),
            closingBalanceMinor = stmtObj.optLongVal("closingBalanceMinor"),
            creditLimitMinor = stmtObj.optLongVal("creditLimitMinor"),
            summaryDebitCount = stmtObj.optIntVal("summaryDebitCount"),
            summaryDebitMinor = stmtObj.optLongVal("summaryDebitMinor"),
            summaryCreditCount = stmtObj.optIntVal("summaryCreditCount"),
            summaryCreditMinor = stmtObj.optLongVal("summaryCreditMinor"),
            summaryVerified = (stmtObj["summaryVerified"] as? Boolean) ?: false,
            rows = stmtRawRows,
        )

        val preparedRows = (root["rows"] as? List<Any?>).orEmpty().mapNotNull { item ->
            val o = item as? Map<String, Any?> ?: return@mapNotNull null
            val rawMap = o["rawRow"] as? Map<String, Any?> ?: return@mapNotNull null
            val dupName = (o["duplicateStatus"] as? String) ?: StatementDuplicateStatus.NONE.name
            val dupStatus = runCatching { StatementDuplicateStatus.valueOf(dupName) }
                .getOrDefault(StatementDuplicateStatus.NONE)
            PreparedStatementRow(
                rowIndex = o.optIntVal("rowIndex") ?: return@mapNotNull null,
                rawRow = parseRawRowMap(rawMap),
                selected = (o["selected"] as? Boolean) ?: true,
                detectedType = (o["detectedType"] as? String) ?: "EXPENSE",
                suggestedTitle = (o["suggestedTitle"] as? String).orEmpty(),
                cleanCounterparty = (o["cleanCounterparty"] as? String).orEmpty(),
                vpaHandle = (o["vpaHandle"] as? String).orEmpty(),
                referenceId = (o["referenceId"] as? String).orEmpty(),
                accountId = o.optLongVal("accountId"),
                targetAccountId = o.optLongVal("targetAccountId"),
                suggestedCategoryId = o.optLongVal("suggestedCategoryId"),
                suggestedStreamId = o.optLongVal("suggestedStreamId"),
                suggestedInvestmentId = o.optLongVal("suggestedInvestmentId"),
                suggestedEmiLoanId = o.optLongVal("suggestedEmiLoanId"),
                suggestedPersonId = o.optLongVal("suggestedPersonId"),
                suggestedTimelineId = o.optLongVal("suggestedTimelineId"),
                splits = (o["splits"] as? List<Any?>).orEmpty().mapNotNull { spAny ->
                    val spMap = spAny as? Map<String, Any?> ?: return@mapNotNull null
                    val pid = spMap.optLongVal("personId") ?: return@mapNotNull null
                    val amt = spMap.optLongVal("amountMinor") ?: return@mapNotNull null
                    if (pid > 0L && amt > 0L) StatementRowSplit(pid, amt) else null
                },
                selfTransferInstitutionHint = (o["selfTransferInstitutionHint"] as? String).orEmpty(),
                duplicateStatus = dupStatus,
                matchedExistingEntryId = o.optLongVal("matchedExistingEntryId"),
                matchedExistingTitle = o["matchedExistingTitle"] as? String,
                matchedExistingEpochDay = o.optLongVal("matchedExistingEpochDay"),
            )
        }

        val newCount = preparedRows.count { it.duplicateStatus == StatementDuplicateStatus.NONE }
        val dupCount = preparedRows.size - newCount
        val selectedCount = preparedRows.count { it.selected }

        SavedStatementDraft(
            id = id,
            savedAtMillis = savedAtMillis,
            fileName = fileName,
            prepared = PreparedStatementImport(
                statement = statement,
                matchedAccountId = matchedAccountId,
                fromEpochDay = fromEpochDay,
                toEpochDay = toEpochDay,
                rows = preparedRows,
                newCount = newCount,
                duplicateCount = dupCount,
                selectedCount = selectedCount,
                balanceCheck = null,
            ),
            keepCurrentBalance = keepCurrentBalance,
        )
    }.getOrNull()

    private fun serializeRawRowMap(r: RawStatementRow): Map<String, Any?> = linkedMapOf(
        "rowIndex" to r.rowIndex,
        "epochDay" to r.epochDay,
        "timeMinutes" to r.timeMinutes,
        "rawNarration" to r.rawNarration,
        "referenceId" to r.referenceId,
        "amountMinor" to r.amountMinor,
        "isCredit" to r.isCredit,
        "runningBalanceMinor" to r.runningBalanceMinor,
        "channel" to r.channel,
    )

    private fun parseRawRowMap(o: Map<String, Any?>): RawStatementRow = RawStatementRow(
        rowIndex = o.optIntVal("rowIndex") ?: 0,
        epochDay = o.optLongVal("epochDay") ?: 0L,
        timeMinutes = o.optIntVal("timeMinutes"),
        rawNarration = (o["rawNarration"] as? String).orEmpty(),
        referenceId = (o["referenceId"] as? String).orEmpty(),
        amountMinor = o.optLongVal("amountMinor") ?: 0L,
        isCredit = (o["isCredit"] as? Boolean) ?: false,
        runningBalanceMinor = o.optLongVal("runningBalanceMinor"),
        channel = (o["channel"] as? String).orEmpty(),
    )

    private fun Map<String, Any?>.optLongVal(key: String): Long? = when (val v = this[key]) {
        is Long -> v
        is Int -> v.toLong()
        is Number -> v.toLong()
        else -> null
    }

    private fun Map<String, Any?>.optIntVal(key: String): Int? = when (val v = this[key]) {
        is Int -> v
        is Long -> v.toInt()
        is Number -> v.toInt()
        else -> null
    }

    private fun writeJsonValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Number -> sb.append(value.toString())
            is String -> writeJsonString(sb, value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeJsonString(sb, k.toString())
                    sb.append(':')
                    writeJsonValue(sb, v)
                }
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                for (i in value.indices) {
                    if (i > 0) sb.append(',')
                    writeJsonValue(sb, value[i])
                }
                sb.append(']')
            }
            else -> writeJsonString(sb, value.toString())
        }
    }

    private fun writeJsonString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    internal fun parseRawJsonForTest(raw: String): Any? = MiniJsonParser(raw).parseRoot()

    private class MiniJsonParser(private val src: String) {
        private var pos = 0

        fun parseRoot(): Any? {
            val value = parseValue()
            skipWs()
            if (pos != src.length) throw IllegalArgumentException("Unexpected trailing content")
            return value
        }

        fun parseValue(): Any? {
            skipWs()
            if (pos >= src.length) throw IllegalArgumentException("Unexpected EOF")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> { expectLiteral("true"); true }
                'f' -> { expectLiteral("false"); false }
                'n' -> { expectLiteral("null"); null }
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            while (pos < src.length) {
                skipWs()
                val key = parseString()
                skipWs()
                if (pos >= src.length || src[pos] != ':') throw IllegalArgumentException("Expected ':'")
                pos++
                map[key] = parseValue()
                skipWs()
                when {
                    pos < src.length && src[pos] == ',' -> pos++
                    pos < src.length && src[pos] == '}' -> { pos++; return map }
                    else -> throw IllegalArgumentException("Expected ',' or '}'")
                }
            }
            throw IllegalArgumentException("Unterminated object")
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return list
            }
            while (pos < src.length) {
                list.add(parseValue())
                skipWs()
                when {
                    pos < src.length && src[pos] == ',' -> pos++
                    pos < src.length && src[pos] == ']' -> { pos++; return list }
                    else -> throw IllegalArgumentException("Expected ',' or ']'")
                }
            }
            throw IllegalArgumentException("Unterminated array")
        }

        private fun parseString(): String {
            if (pos >= src.length || src[pos] != '"') throw IllegalArgumentException("Expected '\"'")
            pos++
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = src[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw IllegalArgumentException("Short unicode escape")
                                val hex = src.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: throw IllegalArgumentException("Invalid unicode escape: $hex")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape: $esc")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (pos < src.length && src[pos] == '-') pos++
            val digitStart = pos
            while (pos < src.length && src[pos].isDigit()) pos++
            if (pos == digitStart) throw IllegalArgumentException("Invalid number")
            val isFloat = if (pos < src.length && (src[pos] == '.' || src[pos] == 'e' || src[pos] == 'E')) {
                if (src[pos] == '.') {
                    pos++
                    val fracStart = pos
                    while (pos < src.length && src[pos].isDigit()) pos++
                    if (pos == fracStart) throw IllegalArgumentException("Invalid fractional number")
                }
                if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                    pos++
                    if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                    val expStart = pos
                    while (pos < src.length && src[pos].isDigit()) pos++
                    if (pos == expStart) throw IllegalArgumentException("Invalid exponent")
                }
                true
            } else false
            val token = src.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull()?.takeIf { it.isFinite() }
                    ?: throw IllegalArgumentException("Invalid number: $token")
            } else {
                token.toLongOrNull()
                    ?: token.toDoubleOrNull()?.takeIf { it.isFinite() }
                    ?: throw IllegalArgumentException("Invalid number: $token")
            }
        }

        private fun expectLiteral(lit: String) {
            if (!src.startsWith(lit, pos)) throw IllegalArgumentException("Expected $lit")
            pos += lit.length
        }

        private fun skipWs() {
            while (pos < src.length && (src[pos] == ' ' || src[pos] == '\t' || src[pos] == '\n' || src[pos] == '\r')) {
                pos++
            }
        }
    }
}
