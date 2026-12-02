/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * Round A — Signal's sticker-CDN certificate pin.
 *
 * WHY THIS EXISTS: Signal's sticker CDN (`cdn.signal.org`) does NOT use a
 * publicly trusted certificate. It serves a SELF-SIGNED certificate issued
 * by "Signal Messenger" itself, which is in no public trust store — SSL
 * Labs rates the host T ("This server's certificate is not trusted", NOT
 * TRUSTED by Mozilla, Apple, Android, Java or Windows; assessed
 * 2026-11-05). Standard TLS validation therefore fails for this host:
 * a browser shows `NET::ERR_CERT_AUTHORITY_INVALID` and Relay's plain
 * `HttpsURLConnection` throws an `SSLHandshakeException`, which the
 * downloader reports as a download failure even though the server is
 * reachable and the pack is there (verified on device 2026-12-01: the
 * manifest downloads instantly once the browser warning is bypassed).
 *
 * Signal's own apps work because they PIN this certificate. The reference
 * client does the same: signalstickers-client bundles Signal's CA
 * (`signalstickers_client/utils/ca/cacert.pem`) and uses it as its trust
 * store (`httpx.AsyncClient(verify=CACERT_PATH)`). This object mirrors
 * that approach for Relay's sticker downloader ([SignalStickerPackDownloader]):
 * an [SSLContext] whose trust manager trusts ONLY Signal's root CA.
 *
 * This is pinning a known certificate, NOT bypassing validation: the
 * default hostname verifier is kept (the leaf's SAN is `cdn.signal.org`),
 * the chain is still verified — it is just verified against Signal's CA
 * instead of the platform's public roots. Nothing else in the app uses
 * this trust store; it applies only to the sticker-pack fetches.
 *
 * The pinned certificate is the ROOT CA (valid 2022-01-26 to 2032-01-24),
 * not the leaf, so Signal rotating its leaf certificate does not break
 * downloads. Fingerprint (SHA-256) for verification:
 * `DD:B0:F9:2B:B9:5C:8D:6F:D2:02:EA:6E:8C:C5:CC:D1:82:B5:44:F8:CD:69:6F:47:D5:80:65:9D:DC:9D:F6:5A`
 * SPKI pin (base64):
 * `x/9gbZ5M3rXrWtjknOS0mSmbPf8v5sPn29Nqb2oK77k=`
 */
object SignalStickerCa {

    /**
     * An [SSLContext] trusting ONLY Signal's root CA, built lazily on
     * first use. `null` if the embedded certificate cannot be parsed —
     * never in practice (the PEM below is verified); a `null` falls back
     * to the platform default trust store in the caller, which rejects
     * `cdn.signal.org`, so the download fails exactly as before rather
     * than crashing.
     */
    val sslContext: SSLContext? by lazy {
        runCatching {
            val factory = CertificateFactory.getInstance("X.509")
            val cert = ByteArrayInputStream(SIGNAL_CA_PEM.toByteArray(Charsets.US_ASCII)).use { input ->
                factory.generateCertificate(input)
            }
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("signal-messenger-root-ca", cert)
            }
            val trustManagerFactory =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                    init(keyStore)
                }
            SSLContext.getInstance("TLS").apply {
                init(null, trustManagerFactory.trustManagers, null)
            }
        }.getOrNull()
    }

    /** Signal Messenger's self-signed root CA (PEM, verified — see KDoc above). */
    private val SIGNAL_CA_PEM = """
    -----BEGIN CERTIFICATE-----
    MIIF2zCCA8OgAwIBAgIUAMHz4g60cIDBpPr1gyZ/JDaaPpcwDQYJKoZIhvcNAQEL
    BQAwdTELMAkGA1UEBhMCVVMxEzARBgNVBAgTCkNhbGlmb3JuaWExFjAUBgNVBAcT
    DU1vdW50YWluIFZpZXcxHjAcBgNVBAoTFVNpZ25hbCBNZXNzZW5nZXIsIExMQzEZ
    MBcGA1UEAxMQU2lnbmFsIE1lc3NlbmdlcjAeFw0yMjAxMjYwMDQ1NTFaFw0zMjAx
    MjQwMDQ1NTBaMHUxCzAJBgNVBAYTAlVTMRMwEQYDVQQIEwpDYWxpZm9ybmlhMRYw
    FAYDVQQHEw1Nb3VudGFpbiBWaWV3MR4wHAYDVQQKExVTaWduYWwgTWVzc2VuZ2Vy
    LCBMTEMxGTAXBgNVBAMTEFNpZ25hbCBNZXNzZW5nZXIwggIiMA0GCSqGSIb3DQEB
    AQUAA4ICDwAwggIKAoICAQDEecifxMHHlDhxbERVdErOhGsLO08PUdNkATjZ1kT5
    1uPf5JPiRbus9F4J/GgBQ4ANSAjIDZuFY0WOvG/i0qvxthpW70ocp8IjkiWTNiA8
    1zQNQdCiWbGDU4B1sLi2o4JgJMweSkQFiyDynqWgHpw+KmvytCzRWnvrrptIfE4G
    PxNOsAtXFbVH++8JO42IaKRVlbfpe/lUHbjiYmIpQroZPGPY4Oql8KM3o39ObPnT
    o1WoM4moyOOZpU3lV1awftvWBx1sbTBL02sQWfHRxgNVF+Pj0fdDMMFdFJobArrL
    VfK2Ua+dYN4pV5XIxzVarSRW73CXqQ+2qloPW/ynpa3gRtYeGWV4jl7eD0PmeHpK
    OY78idP4H1jfAv0TAVeKpuB5ZFZ2szcySxrQa8d7FIf0kNJe9gIRjbQ+XrvnN+ZZ
    vj6d+8uBJq8LfQaFhlVfI0/aIdggScapR7w8oLpvdflUWqcTLeXVNLVrg15cEDwd
    lV8PVscT/KT0bfNzKI80qBq8LyRmauAqP0CDjayYGb2UAabnhefgmRY6aBE5mXxd
    byAEzzCS3vDxjeTD8v8nbDq+SD6lJi0i7jgwEfNDhe9XK50baK15Udc8Cr/ZlhGM
    jNmWqBd0jIpaZm1rzWA0k4VwXtDwpBXSz8oBFshiXs3FD6jHY2IhOR3ppbyd4qRU
    pwIDAQABo2MwYTAOBgNVHQ8BAf8EBAMCAQYwDwYDVR0TAQH/BAUwAwEB/zAdBgNV
    HQ4EFgQUtfNLxuXWS9DlgGuMUMNnW7yx83EwHwYDVR0jBBgwFoAUtfNLxuXWS9Dl
    gGuMUMNnW7yx83EwDQYJKoZIhvcNAQELBQADggIBABUeiryS0qjykBN75aoHO9bV
    PrrX+DSJIB9V2YzkFVyh/io65QJMG8naWVGOSpVRwUwhZVKh3JVp/miPgzTGAo7z
    hrDIoXc+ih7orAMb19qol/2Ha8OZLa75LojJNRbZoCR5C+gM8C+spMLjFf9k3JVx
    dajhtRUcR0zYhwsBS7qZ5Me0d6gRXD0ZiSbadMMxSw6KfKk3ePmPb9gX+MRTS63c
    8mLzVYB/3fe/bkpq4RUwzUHvoZf+SUD7NzSQRQQMfvAHlxk11TVNxScYPtxXDyiy
    3Cssl9gWrrWqQ/omuHipoH62J7h8KAYbr6oEIq+Czuenc3eCIBGBBfvCpuFOgckA
    XXE4MlBasEU0MO66GrTCgMt9bAmSw3TrRP12+ZUFxYNtqWluRU8JWQ4FCCPcz9pg
    MRBOgn4lTxDZG+I47OKNuSRjFEP94cdgxd3H/5BK7WHUz1tAGQ4BgepSXgmjzifF
    T5FVTDTl3ZnWUVBXiHYtbOBgLiSIkbqGMCLtrBtFIeQ7RRTb3L+IE9R0UB0cJB3A
    Xbf1lVkOcmrdu2h8A32aCwtr5S1fBF1unlG7imPmqJfpOMWa8yIF/KWVm29JAPq8
    Lrsybb0z5gg8w7ZblEuB9zOW9M3l60DXuJO6l7g+deV6P96rv2unHS8UlvWiVWDy
    9qfgAJizyy3kqM4lOwBH
    -----END CERTIFICATE-----
    """.trimIndent()
}
