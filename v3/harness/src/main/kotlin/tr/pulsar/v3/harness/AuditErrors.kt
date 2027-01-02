package tr.pulsar.v3.harness

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Audit ağ istisnalarını durum sınıfına ve kısa, sır içermeyen mesaja çevirir. */
internal object AuditErrors {

    fun classify(e: Throwable): Pair<AuditStatus, String> {
        val chain = generateSequence(e) { it.cause }.take(12).toList()
        val dns = chain.any { it is UnknownHostException }
        val timeout = chain.any {
            it is SocketTimeoutException ||
                (
                    it is InterruptedIOException &&
                        (it.message.orEmpty().contains("timeout", true) ||
                            it.message.orEmpty().contains("timed out", true))
                    )
        }
        val ssl = chain.any { it is SSLException }
        val status = when {
            dns -> AuditStatus.DNS_FAIL
            timeout -> AuditStatus.TIMEOUT
            else -> AuditStatus.ERROR
        }
        val category = when {
            dns -> "DNS"
            timeout -> "TIMEOUT"
            ssl -> "SSL"
            e is IOException -> "IO"
            else -> "OTHER"
        }
        return status to category
    }

    fun typeName(e: Throwable): String =
        (generateSequence(e) { it.cause }.lastOrNull() ?: e).javaClass.simpleName

    fun message(e: Throwable): String {
        val chain = generateSequence(e) { it.cause }.take(12).toList()
        val raw = chain.firstOrNull { !it.message.isNullOrBlank() }?.message ?: e.javaClass.simpleName
        return raw.replace(Regex("\\s+"), " ").take(300)
    }
}
