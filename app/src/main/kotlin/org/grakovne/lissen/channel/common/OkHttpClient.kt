package org.grakovne.lissen.channel.common

import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import org.grakovne.lissen.common.withSslBypass
import org.grakovne.lissen.common.withTrustedCertificates
import org.grakovne.lissen.lib.domain.connection.ServerRequestHeader
import org.grakovne.lissen.persistence.preferences.LissenSharedPreferences
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.Lookup
import org.xbill.DNS.SimpleResolver
import org.xbill.DNS.Type
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

fun createOkHttpClient(
  requestHeaders: List<ServerRequestHeader>?,
  preferences: LissenSharedPreferences,
): OkHttpClient {
  var builder =
    OkHttpClient
      .Builder()
      .dns(
        CustomDns(
          listOf(
            "1.1.1.1",
            "8.8.8.8",
            "223.5.5.5",
            "223.6.6.6",
          ),
        ),
      )

  builder =
    when (preferences.getSslBypass()) {
      true -> builder.withSslBypass()
      false -> builder.withTrustedCertificates()
    }

  return builder
    .addInterceptor(loggingInterceptor())
    .addInterceptor { chain -> authInterceptor(chain, preferences, requestHeaders) }
    .connectTimeout(60, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .build()
}

class CustomDns(
  private val dnsServers: List<String>,
) : Dns {
  override fun lookup(hostname: String): List<InetAddress> {
    if (hostname.isEmpty()) throw UnknownHostException("Hostname is empty")

    val results = mutableListOf<InetAddress>()

    for (server in dnsServers) {
      try {
        val resolver = SimpleResolver(server)
        resolver.timeout = java.time.Duration.ofSeconds(3)

        // A + AAAA 查询
        val types = listOf(Type.A, Type.AAAA)

        for (type in types) {
          val lookup = Lookup(hostname, type)
          lookup.setResolver(resolver)
          val records = lookup.run() ?: continue

          for (r in records) {
            when (r) {
              is ARecord -> {
                results.add(
                  InetAddress.getByAddress(hostname, r.address.address),
                )
              }

              is AAAARecord -> {
                results.add(
                  InetAddress.getByAddress(hostname, r.address.address),
                )
              }
            }
          }
        }

        if (results.isNotEmpty()) {
          return results
        }
      } catch (e: Exception) {
        // 当前 DNS 失败，继续下一个
      }
    }
    return Dns.SYSTEM.lookup(hostname)
  }
}

private fun loggingInterceptor() =
  HttpLoggingInterceptor().apply {
    level = HttpLoggingInterceptor.Level.NONE
  }

private fun authInterceptor(
  chain: Interceptor.Chain,
  preferences: LissenSharedPreferences,
  requestHeaders: List<ServerRequestHeader>?,
): Response {
  val original: Request = chain.request()
  val requestBuilder: Request.Builder = original.newBuilder()

  val bearer = preferences.getAccessToken() ?: preferences.getToken()
  bearer?.let { requestBuilder.header("Authorization", "Bearer $it") }

  requestHeaders
    ?.filter { it.name.isNotEmpty() }
    ?.filter { it.value.isNotEmpty() }
    ?.forEach { requestBuilder.header(it.name, it.value) }

  return chain.proceed(requestBuilder.build())
}
