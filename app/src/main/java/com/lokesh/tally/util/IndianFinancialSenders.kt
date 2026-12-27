package com.lokesh.tally.util

import java.util.Locale

data class DltSenderAnalysis(
    val rawSender: String,
    /** Normalized core brand token (e.g. "HDFCBK", "UBISMS", "CNBKSMS", "ONECARD"). */
    val core: String,
    /** TRAI May-2025+ category suffix if present: "T" (Transactional), "S" (Service), "P" (Promo), "G" (Govt), or "". */
    val dltCategorySuffix: String,
    /** Matched verified financial institution metadata, if recognized among 65+ Indian banks/cards/wallets. */
    val institution: FinancialInstitution?,
    /** True if sender passes Gate 1 (not personal number, not -P/-G promo, not muted, not e-commerce/food/OTT brand). */
    val allowed: Boolean,
)

data class FinancialInstitution(
    val canonicalName: String,
    val brandKeywords: List<String>,
    val isCardOnlyIssuer: Boolean = false,
)

/**
 * TRAI 2025–2026 DLT SMS Header Analyzer & Verified Indian Financial Institution Registry.
 *
 * Handles:
 * - Modern 2-letter (`VM-HDFCBK-T`, `AD-ICICIB-S`) and 1-letter (`A-SBIBNK-S`, `J-AXISBK-T`) operator/circle prefixes.
 * - Hyphenated brand headers (`VM-UBI-SMS-T`, `CB-SBI-INB-S`).
 * - 5-to-8 character cores (`HDFCBK`, `CNBKSMS`, `FEDERAL`, `ONECARD`, `SBICARD`).
 * - TRAI May 2025 mandatory `-T`, `-S`, `-P`, `-G` suffixes.
 * - 65+ Indian Public Sector, Private, Small Finance, Foreign, Payments Banks, and Credit Card issuers.
 */
object IndianFinancialSenders {

    private val trailingCategoryRegex = Regex("""^(.*)[-_ ]([TSPG])$""")
    private val leadingOperatorPrefixRegex = Regex("""^[A-Z]{1,2}[-_ ]([A-Z0-9][A-Z0-9-_]{2,12})$""")

    // Non-financial merchant / food / shopping / cab / telecom-pack / OTT / gaming sender cores
    // whose order/delivery/recharge alerts must NEVER be mistaken for bank ledger movements.
    private val nonFinancialMerchantCores = setOf(
        // Food & Quick Commerce
        "SWIGGY", "ZOMATO", "BLINKT", "BLNKIT", "ZEPTOI", "ZEPTON", "BIGBSK", "BBASKT",
        "DOMINO", "PIZZAH", "KFCIND", "MCDIND", "SBUCKS", "EATSUR", "FASOOS", "DUNZOI",
        "LICIOU", "CNTRYD", "FRSHHM",
        // E-Commerce & Retail
        "AMAZON", "AMZNIN", "AMZPAY", "FLPKRT", "MYNTRA", "AJIOIN", "MEESHO", "NYKAAI",
        "TATA1M", "PHRMEZ", "NETMED", "APOLLO", "LENSKT", "DECATH", "CROMAI", "RELDIG",
        "IKEAIN", "ZUDIOI", "TITANI", "PEPFRY", "FRSTCR",
        // Travel, Cabs & Ticketing
        "UBERIN", "OLACAB", "RAPIDO", "NAMMAY", "IRCTCI", "IRCTCR", "MAKEMY", "MMTRIP",
        "GOIBIB", "CLTRIP", "IXIGOI", "REDBUS", "ABHIBS", "INDIGO", "AIRIND", "AKASAA",
        "BKMYSH", "PVRINO", "DISTRC", "PORTER", "URBANC",
        // Telecom Data/Plan Promos (Note: Airtel/Jio Payments Banks use AIRBNK / JIOBNK / JIOPAY)
        "AIRTEL", "JIOINF", "JIOMRT", "JIOFIB", "VICARE", "VODAFN", "BSNLMO", "ACTFIB",
        // OTT, Tech & Gaming
        "NETFLX", "SPOTFY", "GOOGLE", "APPLEI", "HOTSTR", "SONYLV", "DREAM1", "MY11CR",
        "MPLGAM", "WINZOG", "RUMMYC",
    )

    fun analyze(rawSender: String, mutedCores: Set<String> = emptySet()): DltSenderAnalysis {
        val trimmed = rawSender.trim().uppercase(Locale.ENGLISH)
        if (trimmed.isEmpty()) {
            return DltSenderAnalysis(rawSender, "", "", null, allowed = false)
        }

        // 1. Reject personal mobile numbers (+9198..., 98765...) & pure numeric promotional shortcodes (567676, 650012)
        val alnumOnly = trimmed.filter { it.isLetterOrDigit() }
        if (alnumOnly.isEmpty() || alnumOnly.all { it.isDigit() }) {
            return DltSenderAnalysis(rawSender, alnumOnly.take(12), "", null, allowed = false)
        }

        // 2. Strip trailing TRAI DLT category suffix (-T, -S, -P, -G) if present
        var working = trimmed
        var suffix = ""
        val catMatch = trailingCategoryRegex.matchEntire(working)
        if (catMatch != null) {
            working = catMatch.groupValues[1].trim()
            suffix = catMatch.groupValues[2]
        }

        // 3. Strip leading 1- or 2-letter telecom operator/circle prefix (e.g. "VM-", "AX-", "A-", "J-")
        // while preserving hyphenated brand cores like "UBI-SMS" -> "UBISMS"
        val opMatch = leadingOperatorPrefixRegex.matchEntire(working)
        val rawBrand = if (opMatch != null) opMatch.groupValues[1] else working
        val core = rawBrand.filter { it.isLetterOrDigit() }.take(12)

        // 4. Reject TRAI Promotional (-P) and Government public broadcast (-G) categories immediately
        if (suffix == "P" || suffix == "G") {
            return DltSenderAnalysis(rawSender, core, suffix, lookupInstitution(core), allowed = false)
        }

        // 5. Require at least 3 letters in the brand core, not muted, and not a non-financial merchant brand
        if (core.count { it in 'A'..'Z' } < 3) {
            return DltSenderAnalysis(rawSender, core, suffix, null, allowed = false)
        }
        if (core in mutedCores || core in nonFinancialMerchantCores) {
            return DltSenderAnalysis(rawSender, core, suffix, lookupInstitution(core), allowed = false)
        }

        val inst = lookupInstitution(core)
        return DltSenderAnalysis(
            rawSender = rawSender,
            core = core,
            dltCategorySuffix = suffix,
            institution = inst,
            allowed = true,
        )
    }

    fun lookupInstitution(core: String): FinancialInstitution? {
        if (core.isEmpty()) return null
        exactCoreRegistry[core]?.let { return it }
        return prefixRegistry.firstOrNull { (prefix, _) -> core.startsWith(prefix) }?.second
    }

    // ---------- Verified Registry of 65+ Indian Banks, Credit Card Issuers & Payments Banks ----------

    private val SBI = FinancialInstitution("SBI", listOf("sbi", "state bank"))
    private val SBI_CARD = FinancialInstitution("SBI Card", listOf("sbi card", "sbicard", "sbi"), isCardOnlyIssuer = true)
    private val HDFC = FinancialInstitution("HDFC Bank", listOf("hdfc"))
    private val ICICI = FinancialInstitution("ICICI Bank", listOf("icici"))
    private val AXIS = FinancialInstitution("Axis Bank", listOf("axis"))
    private val KOTAK = FinancialInstitution("Kotak Bank", listOf("kotak"))
    private val BOB = FinancialInstitution("Bank of Baroda", listOf("baroda", "bob"))
    private val BOB_CARD = FinancialInstitution("BoB Card", listOf("bobcard", "bob card", "baroda"), isCardOnlyIssuer = true)
    private val PNB = FinancialInstitution("PNB", listOf("pnb", "punjab national"))
    private val CANARA = FinancialInstitution("Canara Bank", listOf("canara"))
    private val UNION = FinancialInstitution("Union Bank", listOf("union bank", "ubi", "union"))
    private val IDFC = FinancialInstitution("IDFC FIRST Bank", listOf("idfc"))
    private val INDUSIND = FinancialInstitution("IndusInd Bank", listOf("indusind"))
    private val YES = FinancialInstitution("Yes Bank", listOf("yes bank", "yes"))
    private val FEDERAL = FinancialInstitution("Federal Bank", listOf("federal", "jupiter", "fi "))
    private val BOI = FinancialInstitution("Bank of India", listOf("bank of india", "boi"))
    private val INDIAN_BANK = FinancialInstitution("Indian Bank", listOf("indian bank", "indbnk", "allahabad"))
    private val CENTRAL_BANK = FinancialInstitution("Central Bank", listOf("central bank"))
    private val IOB = FinancialInstitution("Indian Overseas Bank", listOf("indian overseas", "iob"))
    private val UCO = FinancialInstitution("UCO Bank", listOf("uco"))
    private val MAHA = FinancialInstitution(
        "Bank of Maharashtra",
        listOf("bank of maharashtra", "maharashtra", "mahabank", "mahabk", "bom ")
    )
    private val PSB = FinancialInstitution("Punjab & Sind Bank", listOf("punjab & sind", "psb"))
    private val IDBI = FinancialInstitution("IDBI Bank", listOf("idbi"))
    private val RBL = FinancialInstitution("RBL Bank", listOf("rbl"))
    private val RBL_CARD = FinancialInstitution("RBL Card", listOf("rbl"), isCardOnlyIssuer = true)
    private val AU = FinancialInstitution("AU Small Finance Bank", listOf("au bank", "au small", "au "))
    private val BANDHAN = FinancialInstitution("Bandhan Bank", listOf("bandhan"))
    private val SIB = FinancialInstitution("South Indian Bank", listOf("south indian", "sib"))
    private val KARNATAKA = FinancialInstitution("Karnataka Bank", listOf("karnataka", "ktk"))
    private val KVB = FinancialInstitution("Karur Vysya Bank", listOf("karur", "kvb"))
    private val CUB = FinancialInstitution("City Union Bank", listOf("city union", "cub"))
    private val CSB = FinancialInstitution("CSB Bank", listOf("csb", "jupiter"))
    private val EQUITAS = FinancialInstitution("Equitas Bank", listOf("equitas"))
    private val UJJIVAN = FinancialInstitution("Ujjivan Bank", listOf("ujjivan"))
    private val JANA = FinancialInstitution("Jana Bank", listOf("jana"))
    private val JK = FinancialInstitution("J&K Bank", listOf("j&k", "jammu"))
    private val DCB = FinancialInstitution("DCB Bank", listOf("dcb"))
    private val TMB = FinancialInstitution("TMB Bank", listOf("tamilnad", "tmb"))
    private val HSBC = FinancialInstitution("HSBC", listOf("hsbc"))
    private val STANCHART = FinancialInstitution("Standard Chartered", listOf("standard chartered", "stanchart", "scb"))
    private val CITI = FinancialInstitution("Citibank", listOf("citi"))
    private val DBS = FinancialInstitution("DBS Bank", listOf("dbs"))
    private val AMEX = FinancialInstitution("American Express", listOf("amex", "american express"), isCardOnlyIssuer = true)
    private val ONECARD = FinancialInstitution("OneCard", listOf("onecard", "one card"), isCardOnlyIssuer = true)
    private val SLICE = FinancialInstitution("Slice", listOf("slice"))
    private val UNI = FinancialInstitution("Uni Card", listOf("uni card", "uni "), isCardOnlyIssuer = true)
    private val PAYTM_BANK = FinancialInstitution("Paytm Bank", listOf("paytm"))
    private val AIRTEL_BANK = FinancialInstitution("Airtel Bank", listOf("airtel"))
    private val JIO_BANK = FinancialInstitution("Jio Payments Bank", listOf("jio"))
    private val IPPB = FinancialInstitution("India Post Bank", listOf("india post", "ippb", "post office"))
    private val FINO = FinancialInstitution("Fino Bank", listOf("fino"))
    private val SARASWAT = FinancialInstitution("Saraswat Bank", listOf("saraswat"))
    private val COSMOS = FinancialInstitution("Cosmos Bank", listOf("cosmos"))
    private val TJSB = FinancialInstitution("TJSB Bank", listOf("tjsb"))
    private val SVC = FinancialInstitution("SVC Bank", listOf("svc"))
    private val MAHA_GRAMIN = FinancialInstitution("Maharashtra Gramin Bank", listOf("maharashtra gramin", "mahagramin", "mgb"))
    private val VKG_GRAMIN = FinancialInstitution("Vidarbha Konkan Gramin Bank", listOf("vidarbha konkan", "vkgb"))
    private val GP_PARSIK = FinancialInstitution("GP Parsik Bank", listOf("parsik"))
    private val DNS = FinancialInstitution("DNS Bank", listOf("dns bank", "dombivli"))
    private val ABHYUDAYA = FinancialInstitution("Abhyudaya Bank", listOf("abhyudaya"))
    private val NKGSB = FinancialInstitution("NKGSB Bank", listOf("nkgsb"))
    private val JANATA_PUNE = FinancialInstitution("Janata Sahakari Bank", listOf("janata sahakari", "jsb"))
    private val BASSEIN = FinancialInstitution("Bassein Catholic Bank", listOf("bassein"))

    private val exactCoreRegistry: Map<String, FinancialInstitution> = mapOf(
        // SBI & SBI Card
        "SBIBNK" to SBI, "SBIINB" to SBI, "SBIUPI" to SBI, "SBIPSG" to SBI,
        "CBSSBI" to SBI, "SBICMS" to SBI, "SBGMBS" to SBI, "ATMSBI" to SBI, "SBIATM" to SBI,
        "SBICRD" to SBI_CARD, "SBICARD" to SBI_CARD,
        // HDFC
        "HDFCBK" to HDFC, "HDFCBN" to HDFC, "HDFCCC" to HDFC, "HDFC" to HDFC,
        // ICICI
        "ICICIB" to ICICI, "ICICIT" to ICICI, "ICICIC" to ICICI,
        // Axis
        "AXISBK" to AXIS, "AXISCC" to AXIS, "AXISMR" to AXIS,
        // Kotak
        "KOTAKB" to KOTAK, "KOTAKM" to KOTAK, "KBANKT" to KOTAK,
        // Bank of Baroda
        "BARODB" to BOB, "BOBTXN" to BOB, "BOBSMS" to BOB, "BOBUPI" to BOB,
        "BOBCRD" to BOB_CARD, "BOBFIN" to BOB_CARD,
        // PNB
        "PNBSMS" to PNB, "PUNBSB" to PNB, "PNBUPI" to PNB, "PNBCRD" to PNB,
        // Canara
        "CANBNK" to CANARA, "CNBKSMS" to CANARA, "CANARA" to CANARA,
        // Union Bank
        "UNIONB" to UNION, "UBISMS" to UNION, "UBIBNK" to UNION, "UBIUPI" to UNION,
        // IDFC FIRST
        "IDFCFB" to IDFC, "IDFCBK" to IDFC, "IDFCCC" to IDFC,
        // IndusInd
        "INDUSB" to INDUSIND, "INDSMS" to INDUSIND, "INDUSC" to INDUSIND,
        // Yes Bank
        "YESBNK" to YES, "YESBCC" to YES, "YESUPI" to YES,
        // Federal Bank (also powers Jupiter / Fi)
        "FEDBNK" to FEDERAL, "FEDERAL" to FEDERAL, "FEDCRD" to FEDERAL, "JUPITR" to FEDERAL, "EPIFII" to FEDERAL,
        // Other PSU Banks
        "BOIIND" to BOI, "BOISMS" to BOI, "BKOFIN" to BOI, "BOIUPI" to BOI,
        "INDBNK" to INDIAN_BANK, "INDBKS" to INDIAN_BANK,
        "CENTBK" to CENTRAL_BANK, "CBISMS" to CENTRAL_BANK, "CBICOR" to CENTRAL_BANK, "CBIIND" to CENTRAL_BANK,
        "IOBCHN" to IOB, "IOBIND" to IOB, "IOBSMS" to IOB, "IOBUPI" to IOB,
        "UCOBNK" to UCO, "UCOSMS" to UCO,
        "MAHABK" to MAHA, "BOMBNK" to MAHA, "BMHABK" to MAHA, "MAHBNK" to MAHA, "BOMSMS" to MAHA, "MAHUPI" to MAHA,
        "PSBANK" to PSB, "PSBSMS" to PSB,
        "IDBIBK" to IDBI, "IDBITX" to IDBI,
        // Private, Regional, Co-op & Small Finance Banks
        "RBLBNK" to RBL, "RBLUPI" to RBL, "RBLCRD" to RBL_CARD, "RBLCCC" to RBL_CARD,
        "AUBANK" to AU, "AUUBANK" to AU, "AUSFBK" to AU,
        "BDNBNK" to BANDHAN, "BANDHN" to BANDHAN,
        "SIBSMS" to SIB, "SIBBNK" to SIB,
        "KTKBNK" to KARNATAKA, "KARBNK" to KARNATAKA,
        "KVBSMS" to KVB, "KVBBNK" to KVB,
        "CUBANK" to CUB, "CUBSMS" to CUB,
        "CSBBNK" to CSB, "CSBSMS" to CSB,
        "EQUITB" to EQUITAS, "EQSBANK" to EQUITAS,
        "UJJIVN" to UJJIVAN, "UJJSFB" to UJJIVAN,
        "JANABK" to JANA, "JANSFB" to JANA,
        "JKBANK" to JK, "JKBSMS" to JK,
        "DCBBANK" to DCB, "DCBSMS" to DCB,
        "TMBSMS" to TMB, "TMBBNK" to TMB,
        "SARBNK" to SARASWAT, "SRSWAT" to SARASWAT, "SISMS" to SARASWAT,
        "COSBNK" to COSMOS, "COSMOS" to COSMOS,
        "TJSBNK" to TJSB, "TJSBAN" to TJSB, "TJSBSB" to TJSB,
        "SVCBNK" to SVC, "SVCWRL" to SVC, "SVCBK" to SVC,
        "MAHGB" to MAHA_GRAMIN, "MGBANK" to MAHA_GRAMIN, "MAHGRA" to MAHA_GRAMIN, "MGBK" to MAHA_GRAMIN,
        "VKGBNK" to VKG_GRAMIN,
        "GPPBNK" to GP_PARSIK, "PARSIK" to GP_PARSIK,
        "DNSBNK" to DNS, "DOMBNK" to DNS,
        "ABHYUD" to ABHYUDAYA, "ABHBNK" to ABHYUDAYA,
        "NKGSBB" to NKGSB, "NKGSBK" to NKGSB,
        "JSBPUN" to JANATA_PUNE, "JSBBNK" to JANATA_PUNE,
        "BCBBNK" to BASSEIN,
        // Foreign Banks
        "HSBCIN" to HSBC, "HSBCBK" to HSBC,
        "SCBANK" to STANCHART, "STANCH" to STANCHART,
        "CITIBK" to CITI, "CITIBA" to CITI,
        "DBSBANK" to DBS, "DBSINB" to DBS,
        // Cards & Fintech Issuers
        "AMEXIN" to AMEX, "AMEXBT" to AMEX, "AMEXEP" to AMEX,
        "ONECARD" to ONECARD, "ONECRD" to ONECARD, "FPLCRD" to ONECARD,
        "SLICEI" to SLICE, "NESFBK" to SLICE,
        "UNICRD" to UNI, "UNICAR" to UNI,
        // Payments Banks
        "PAYTMB" to PAYTM_BANK, "PYTMBK" to PAYTM_BANK,
        "AIRBNK" to AIRTEL_BANK, "APBANK" to AIRTEL_BANK,
        "JIOBNK" to JIO_BANK, "JIOPAY" to JIO_BANK,
        "IPPBSM" to IPPB, "IPPBBK" to IPPB,
        "FINOBK" to FINO,
    )

    private val prefixRegistry: List<Pair<String, FinancialInstitution>> = listOf(
        "SBICRD" to SBI_CARD,
        "MAHAB" to MAHA,
        "HDFC" to HDFC,
        "ICICI" to ICICI,
        "AXIS" to AXIS,
        "KOTAK" to KOTAK,
        "IDFC" to IDFC,
        "INDUS" to INDUSIND,
        "FEDB" to FEDERAL,
        "YESB" to YES,
        "AMEX" to AMEX,
        "ONEC" to ONECARD,
        "TJSB" to TJSB,
        "SVCB" to SVC,
    )
}
