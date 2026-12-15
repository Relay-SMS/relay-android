/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.smishing

/**
 * United States coverage for the offline scam detector.
 *
 * The detector this feeds ([SmishingDetector]) shipped with France, Germany,
 * Italy, Spain, the United Kingdom and Ireland. English had five urgency
 * phrases, PayPal and Amazon were the only US lookalike domains watched, and
 * there was no US premium-rate pattern at all — so the classic US texts
 * (USPS redelivery fee, unpaid toll, IRS arrest, bank account locked,
 * gift-card payment) scored at most one signal and never showed the banner.
 *
 * Everything here is data plus two small pure checks, merged into the
 * detector's existing lists. The calibration is unchanged: one signal never
 * warns, two do. That is what makes phrases real banks also use
 * ("unusual activity", "card declined") safe to include — a genuine bank
 * alert links to its exact official domain, which is not a signal, while
 * the scam version pairs the phrase with a shortener, a lookalike domain,
 * a premium number or a suspicious link.
 *
 * Like the other countries, these lists apply to every message regardless
 * of where the user is: a US number travelling abroad still gets US scams.
 */
internal object UsScamSignals {

    /**
     * US urgency / impersonation phrases, matched as lowercase substrings.
     *
     * Deliberately absent, because ordinary people write them: bare
     * "gift card", "wire transfer", "zelle", "venmo", "tech support",
     * "confirm now". Only the scam-script forms are here ("purchase gift
     * cards", "send a wire transfer", "do not tell anyone").
     */
    val URGENCY_PHRASES: Set<String> = setOf(
        // Account / bank impersonation
        "account locked", "account suspended", "account frozen",
        "account will be closed", "account verification required",
        "verification required", "verify your identity",
        "unusual activity", "suspicious activity", "fraud department",
        "payment declined", "card declined", "transaction declined",
        "update your payment information", "update your billing",
        "confirm your password", "enter your password",
        "action required", "immediate action required",
        "final notice", "last warning", "within 24 hours",
        "in the next 24 hours", "will be suspended", "will be terminated",
        // Package / delivery (USPS, FedEx, UPS impersonation)
        "package held", "package is on hold", "package is waiting",
        "parcel is waiting", "delivery failed", "failed delivery",
        "redelivery fee", "pay the delivery fee", "customs fee",
        // Toll impersonation (E-ZPass, SunPass and friends)
        "unpaid toll", "toll balance", "outstanding toll", "toll fee due",
        // Government impersonation
        "arrest warrant", "warrant for your arrest",
        "social security administration", "social security suspended",
        "social security number has been suspended", "ssn suspended",
        "internal revenue service", "tax refund",
        "service will be disconnected", "power will be disconnected",
        "shut off your power",
        // Payment-script scams
        "purchase gift cards", "pay using gift cards", "gift card codes",
        "send a wire transfer", "wire the money",
        "bitcoin atm", "crypto atm",
        "send money via zelle", "pay via cash app", "send via venmo",
        "claim your prize", "you have won", "you've won", "you’ve won",
        // Secrecy / control scripts
        "do not tell anyone", "don't tell anyone", "don’t tell anyone",
        "keep this secret", "keep it secret", "do not hang up",
        "stay on the line", "remote access", "anydesk", "teamviewer",
        "your computer has a virus", "computer is infected",
        // Verification-code theft
        "share the code", "tell me the code", "read me the code",
        "send me the verification code",
    )

    /**
     * US official domains watched for lookalikes. Exact hosts never warn;
     * near-miss labels, the exact name on a throwaway TLD, and (for the
     * government/postal/toll names in [CONCATENATION_NAMES]) the exact name
     * hyphen-joined to another word do.
     */
    val OFFICIAL_DOMAINS: Set<String> = setOf(
        // Government / postal / toll
        "usps.com", "irs.gov", "ssa.gov", "medicare.gov", "medicaid.gov",
        "ezpass.com", "sunpass.com",
        // Carriers
        "fedex.com", "ups.com", "dhl.com",
        // Banks / payments
        "chase.com", "bankofamerica.com", "wellsfargo.com", "citi.com",
        "capitalone.com", "usbank.com", "pnc.com", "truist.com",
        "americanexpress.com", "discover.com",
        // Tech / retail
        "apple.com", "microsoft.com", "google.com", "netflix.com",
        "facebook.com", "instagram.com", "walmart.com", "target.com",
        "ebay.com",
        // Telecom
        "att.com", "verizon.com", "t-mobile.com", "tmobile.com",
        "xfinity.com",
    )

    /**
     * Official names that are also ordinary words, or one typo away from
     * one. Excluded from the fuzzy letter-only comparison only — the exact
     * name on a throwaway TLD, a digit homoglyph ("u5ps", "paypa1" style)
     * and hyphen concatenation still catch their impersonators.
     *
     * Measured collisions that put names here: apps/usps, city/citi,
     * phase/chase, apply/apple, goggle/google, ebony/ebay, trust/truist,
     * horizon/verizon, infinity/xfinity, bypass/ezpass, mobile/tmobile.
     */
    val COMMON_LABELS: Set<String> = setOf(
        "usps", "chase", "citi", "truist", "discover",
        "apple", "google", "target", "ebay",
        "verizon", "t-mobile", "tmobile", "xfinity", "ezpass",
    )

    /**
     * Names where the exact name hyphen-joined to another word
     * ("usps-redelivery", "ezpass-pay", "irs-refund") is a reliable
     * impersonation signal: agencies and toll operators that publish one
     * domain and do not decline it. Commercial brands stay out — the UPS
     * Store and FedEx Office have real hyphenated domains.
     */
    val CONCATENATION_NAMES: Set<String> = setOf(
        "usps",
        "irs",
        "ssa",
        "medicare",
        "ezpass",
        "sunpass",
    )

    /** Shorteners seen in US campaigns, beyond the detector's base list. */
    val URL_SHORTENER_HOSTS: Set<String> = setOf(
        "t.ly",
        "bl.ink",
        "v.ht",
        "x.co",
    )

    /**
     * US premium-rate numbers: the 900 area code, with or without the
     * leading 1. Matched on the separator-compacted body, with the same
     * letter/digit borders as the detector's other premium patterns, so
     * an order reference glued to letters does not count. A bare 10-digit
     * run starting 900 can still be an order number — which is why this
     * is one signal of two, never a warning on its own.
     */
    private val PREMIUM_NUMBER_REGEX = Regex(
        """(?<![\p{L}\p{N}])(?<![\p{L}\p{N}]-)1?900\d{7}(?![\p{L}\p{N}])(?!-[\p{L}\p{N}])""",
    )

    fun containsPremiumNumber(compactBody: String): Boolean =
        PREMIUM_NUMBER_REGEX.containsMatchIn(compactBody)

    /**
     * Throwaway TLDs for the generic suspicious-link check. Narrower than
     * the detector's brand-on-cheap-TLD list: .link, .live, .online,
     * .site, .help and .support have enough legitimate small-business use
     * that a bare link on one should not count without a brand name on it.
     */
    private val RISKY_TLDS = setOf(
        "top", "xyz", "click", "icu", "cyou", "rest", "quest", "monster",
        "sbs", "bond", "cam", "buzz", "gq", "tk", "ml", "cf", "ga",
    )

    /** A link whose host is a raw IP address: http://185.22.10.4/pay */
    private val IP_LINK_REGEX = Regex("""https?://\d{1,3}(?:\.\d{1,3}){3}""")

    /** Punycode host label (xn--…), the IDN-homograph shape. */
    private val PUNYCODE_REGEX = Regex("""\bxn--[a-z0-9-]{2,}""")

    /** Bare or schemed host token, for the risky-TLD check. */
    private val HOST_REGEX = Regex(
        """\b([a-z0-9\-]{2,}(?:\.[a-z0-9\-]{2,}){1,3})\b""",
    )

    /**
     * A link shape no legitimate US bank, agency or carrier texts from:
     * a raw IP address, a punycode host, or a throwaway TLD. Counts as
     * one signal; the banner still needs a second (usually the urgency
     * or impersonation wording that brought the link).
     */
    fun containsSuspiciousLink(lowerBody: String): Boolean {
        if (IP_LINK_REGEX.containsMatchIn(lowerBody)) return true
        if (PUNYCODE_REGEX.containsMatchIn(lowerBody)) return true
        return HOST_REGEX.findAll(lowerBody).take(30).any { match ->
            match.groupValues[1].substringAfterLast(".") in RISKY_TLDS
        }
    }
}
