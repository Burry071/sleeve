package com.sleeve.app.download.engine

import java.net.InetAddress

/**
 * Unit tests use fictional hosts (`example.com`, `cdn.example`, …). Production
 * SSRF now resolves DNS, so tests install a resolver that answers those names
 * with a stable public address unless a test is intentionally probing private
 * answers.
 */
internal object SsrfTestFixtures {
    val PUBLIC_V4: InetAddress = InetAddress.getByName("93.184.216.34")

    val publicOnlyResolver: HostAddressResolver =
        HostAddressResolver { listOf(PUBLIC_V4) }
}
