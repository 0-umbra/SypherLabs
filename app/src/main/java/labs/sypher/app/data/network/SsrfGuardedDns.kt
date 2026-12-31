package labs.sypher.app.data.network

import labs.sypher.app.domain.gateway.EndpointValidator
import okhttp3.Dns
import java.io.IOException
import java.net.InetAddress

class SsrfBlockedException(message: String) : IOException(message)

/**
 * DNS resolver that pins lookups to the configured endpoint host and validates
 * resolved IP addresses against SSRF / DNS-rebinding rules before TCP connection.
 */
class SsrfGuardedDns(
    private val expectedHost: String,
    private val allowPrivateOrLocal: Boolean,
    private val loopbackOnly: Boolean = false,
    private val delegate: Dns = Dns.SYSTEM,
) : Dns {

    private val normalizedExpectedHost = expectedHost.trim().removeSurrounding("[", "]")
    private val effectiveLoopbackOnly = loopbackOnly || EndpointValidator.isLoopbackHost(normalizedExpectedHost)

    override fun lookup(hostname: String): List<InetAddress> {
        val normalizedHostname = hostname.trim().removeSurrounding("[", "]")
        if (!normalizedHostname.equals(normalizedExpectedHost, ignoreCase = true)) {
            throw SsrfBlockedException(
                "Blocked network request to unexpected host \"$hostname\". Credentials may only be sent to the configured endpoint.",
            )
        }

        val resolved = delegate.lookup(hostname)
        if (resolved.isEmpty()) {
            throw SsrfBlockedException("Endpoint host \"$hostname\" did not resolve to any network address.")
        }

        val unsafe = resolved.firstOrNull { address ->
            EndpointValidator.isDisallowedResolvedAddress(
                address = address,
                allowPrivateOrLocal = allowPrivateOrLocal,
                loopbackOnly = effectiveLoopbackOnly,
                expectedHost = normalizedExpectedHost,
            )
        }
        if (unsafe != null) {
            throw SsrfBlockedException(
                "Blocked unsafe resolved network address for \"$hostname\" (SSRF protection).",
            )
        }

        return resolved
    }
}
