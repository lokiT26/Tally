package com.lokesh.tally.util

import com.lokesh.tally.data.EntryType
import com.lokesh.tally.data.EntryWithItems
import com.lokesh.tally.data.Person
import java.util.Locale

data class ParsedTitleTags(
    val cleanTitle: String,
    val place: String,
    val people: List<String>,
)

/**
 * Zero-clutter inline parser for `@Place` and `w/ Person` tags typed inside an entry title.
 *
 * Examples:
 * - `"Coffee @ Blue Tokai"` -> cleanTitle=`"Coffee"`, place=`"Blue Tokai"`, people=`[]`
 * - `"Dinner w/ Riya, Aman @ Truffles"` -> cleanTitle=`"Dinner"`, place=`"Truffles"`, people=`["Riya", "Aman"]`
 * - `"Lunch @ Social w/ Rahul & Priya"` -> cleanTitle=`"Lunch"`, place=`"Social"`, people=`["Rahul", "Priya"]`
 *
 * Safeguards:
 * - Emails / UPI VPAs (`bluetokai@axisbank`) are ignored because `@` is not preceded by whitespace or start-of-line.
 * - Unit prices (`3 tickets @ 250`, `Apples @ ₹120/kg`, `2 coffees @ 180 each`) are ignored and preserved in `cleanTitle`.
 */
object TitleTagParser {
    private val markerRegex = Regex("""(?:^|\s+)(@|[wW]/)\s*""")
    private val unitPriceRegex = Regex(
        """^[₹$€£¥]?\s*\d+(?:[.,]\d+)?(?:\s*(?:/|per\b|each\b|pc\b|pcs\b|kg\b|g\b|gm\b|l\b|ml\b).*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val personSplitRegex = Regex("""\s*(?:,|&|\band\b)\s*""", RegexOption.IGNORE_CASE)
    private val multiSpaceCollapseRegex = Regex("""\s{2,}""")
    private val nonPlaceRolesLower = setOf("landlord", "employer", "employer payroll", "payroll")
    private val p2pPersonPrefixRegex = Regex(
        """^(?:settled\s+by|got\s+paid\s+back\s+by|repaid|lent\s+to|borrowed\s+from|sent\s+to|transferred\s+to|transfer\s+to|money\s+to|money\s+from|received\s+from|gift\s+for|upi\s+to)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Collects all lowercase person names known across the user's People directory and explicit `w/ Name` tags.
     */
    fun collectKnownPeopleLower(
        entries: List<EntryWithItems>,
        people: List<Person>,
    ): Set<String> = buildSet {
        for (p in people) {
            val n = p.name.trim().lowercase(Locale.ROOT)
            if (n.isNotEmpty()) add(n)
        }
        for (item in entries) {
            val rawTitle = item.entry.title
            if (!rawTitle.contains("w/", ignoreCase = true)) continue
            val inlinePeople = extract(rawTitle).people
            for (name in inlinePeople) {
                val n = name.trim().lowercase(Locale.ROOT)
                if (n.isNotEmpty()) add(n)
            }
        }
    }

    /**
     * Context-aware extraction for a [com.lokesh.tally.data.LedgerEntry]:
     * - Explicit `@Place` typed in [rawTitle] is ALWAYS honored as a place (`📍`).
     * - Untagged [fallbackMerchant] (`entry.merchantOrPerson`) is ONLY treated as a place on `EXPENSE` entries
     *   when it is NOT a known person, NOT an inline `w/` person, and NOT a P2P/role counterparty (e.g. IOU settlement,
     *   `"Settled by Aman"`, `"Sent to Rahul"`, `"Landlord"`). When [fallbackMerchant] matches a known person,
     *   it is routed to [ParsedTitleTags.people] (`👤`) instead of [ParsedTitleTags.place] (`📍`).
     */
    fun extractForEntry(
        entryType: String,
        rawTitle: String,
        fallbackMerchant: String = "",
        knownPeopleLower: Set<String> = emptySet(),
    ): ParsedTitleTags {
        val fromTitleOnly = extract(rawTitle, fallbackMerchant = "")
        if (fromTitleOnly.place.isNotBlank()) {
            return fromTitleOnly
        }
        val fb = fallbackMerchant.trim()
        if (fb.isEmpty()) return fromTitleOnly

        val fbLower = fb.lowercase(Locale.ROOT)
        val matchesInlinePerson = fromTitleOnly.people.any { it.equals(fb, ignoreCase = true) }
        val matchesKnownPerson = fbLower in knownPeopleLower
        val p2pTarget = p2pPersonPrefixRegex.find(fromTitleOnly.cleanTitle)?.groupValues?.getOrNull(1)?.trim()
        val isP2pCounterparty = p2pTarget != null && p2pTarget.equals(fb, ignoreCase = true)

        if (matchesInlinePerson || matchesKnownPerson || isP2pCounterparty) {
            val mergedPeople = if (matchesInlinePerson) {
                fromTitleOnly.people
            } else {
                fromTitleOnly.people + fb
            }
            return fromTitleOnly.copy(place = "", people = mergedPeople)
        }

        // Only actual EXPENSE entries should fall back from untagged `merchantOrPerson` to a physical `📍` Place;
        // Income payers ("Employer Payroll"), Investments ("Zerodha Coin"), Transfers, and IOUs are not places.
        if (entryType != EntryType.EXPENSE || fbLower in nonPlaceRolesLower) {
            return fromTitleOnly
        }

        return fromTitleOnly.copy(place = fb)
    }

    fun extract(rawTitle: String, fallbackMerchant: String = ""): ParsedTitleTags {
        val trimmed = rawTitle.trim()
        if (trimmed.isEmpty()) {
            return ParsedTitleTags(
                cleanTitle = "",
                place = fallbackMerchant.trim(),
                people = emptyList(),
            )
        }

        val matches = markerRegex.findAll(trimmed).toList()
        if (matches.isEmpty()) {
            return ParsedTitleTags(
                cleanTitle = trimmed,
                place = fallbackMerchant.trim(),
                people = emptyList(),
            )
        }

        val removeRanges = ArrayList<IntRange>()
        var extractedPlace = ""
        val extractedPeople = ArrayList<String>()

        for (i in matches.indices) {
            val m = matches[i]
            val token = m.groupValues[1]
            val valueStart = m.range.last + 1
            val valueEnd = if (i + 1 < matches.size) matches[i + 1].range.first else trimmed.length
            val rawValue = if (valueStart <= valueEnd) trimmed.substring(valueStart, valueEnd).trim() else ""
            if (rawValue.isEmpty()) continue

            if (token == "@") {
                val hasLetter = rawValue.any { it.isLetter() }
                val isUnitPrice = unitPriceRegex.matches(rawValue)
                if (hasLetter && !isUnitPrice) {
                    extractedPlace = rawValue.trimEnd(',', ';', '.')
                    if (extractedPlace.isNotBlank()) {
                        removeRanges.add(m.range.first until valueEnd)
                    }
                }
            } else {
                // w/ or W/
                val names = rawValue
                    .split(personSplitRegex)
                    .map { it.trim().trimEnd(',', ';', '.') }
                    .filter { it.isNotBlank() && it.any { ch -> ch.isLetter() } }
                if (names.isNotEmpty()) {
                    names.forEach { n ->
                        if (extractedPeople.none { it.equals(n, ignoreCase = true) }) {
                            extractedPeople.add(n)
                        }
                    }
                    removeRanges.add(m.range.first until valueEnd)
                }
            }
        }

        val clean = if (removeRanges.isEmpty()) {
            trimmed
        } else {
            val sb = StringBuilder(trimmed.length)
            var cursor = 0
            for (r in removeRanges) {
                if (r.first > cursor) {
                    sb.append(trimmed, cursor, r.first)
                }
                cursor = r.last + 1
            }
            if (cursor < trimmed.length) {
                sb.append(trimmed, cursor, trimmed.length)
            }
            sb.toString().replace(multiSpaceCollapseRegex, " ").trim()
        }

        val finalPlace = extractedPlace.ifBlank { fallbackMerchant.trim() }
        return ParsedTitleTags(
            cleanTitle = clean,
            place = finalPlace,
            people = extractedPeople,
        )
    }
}
