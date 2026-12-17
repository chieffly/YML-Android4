package com.korenskoy.yandexmusic.legacy

import com.korenskoy.yandexmusic.data.network.YandexMusicApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.ResponseBody
import okhttp3.TlsVersion
import retrofit2.Converter
import retrofit2.Retrofit
import java.io.IOException
import java.lang.reflect.Type
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

internal class LegacyTransport {
    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    val files: OkHttpClient

    init {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as java.security.KeyStore?)
        val trust = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
        val ssl = SSLContext.getInstance("TLS")
        ssl.init(null, arrayOf<TrustManager>(trust), LegacyEntropy.random)
        val https = ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS)
            .tlsVersions(TlsVersion.TLS_1_2)
            .allEnabledCipherSuites()
            .build()
        files = OkHttpClient.Builder()
            .sslSocketFactory(Tls12SocketFactory(ssl.socketFactory), trust)
            .connectionSpecs(listOf(https))
            .followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    fun api(token: String): YandexMusicApi {
        val client = files.newBuilder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val request = chain.request()
                val url = request.url()
                if (!url.isHttps || url.host() !in apiHosts) throw IOException("Недопустимый адрес API")
                val builder = request.newBuilder().header("Authorization", "OAuth $token")
                if (request.header("User-Agent") == null) {
                    builder.header("User-Agent", "YandexMusic/2024.01.0 (Android)")
                }
                if (request.header("X-Yandex-Music-Client") == null) {
                    builder.header("X-Yandex-Music-Client", "YandexMusicAndroid/2024.01.0")
                }
                chain.proceed(builder.build())
            }.build()
        return Retrofit.Builder()
            .baseUrl("https://api.music.yandex.net/")
            .client(client)
            .addConverterFactory(JsonConverter(json))
            .build()
            .create(YandexMusicApi::class.java)
    }

    fun httpsUrl(value: String): HttpUrl = HttpUrl.parse(value)?.takeIf { it.isHttps }
        ?: throw IOException("Ожидался адрес HTTPS")

    fun readText(value: String, maxBytes: Int = 1024 * 1024): String {
        val request = Request.Builder().url(httpsUrl(value)).build()
        return files.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code()}")
            val source = response.body()?.source() ?: throw IOException("Пустой ответ")
            if (source.request(maxBytes.toLong() + 1)) throw IOException("Ответ слишком большой")
            source.readUtf8()
        }
    }

    companion object {
        private val apiHosts = setOf("api.music.yandex.net", "login.yandex.ru")
    }
}

private class JsonConverter(private val json: Json) : Converter.Factory() {
    override fun responseBodyConverter(
        type: Type, annotations: Array<Annotation>, retrofit: Retrofit
    ): Converter<ResponseBody, *> {
        val serializer = serializer(type)
        return Converter<ResponseBody, Any?> { body ->
            body.use { json.decodeFromString(serializer, it.string()) }
        }
    }

    override fun requestBodyConverter(
        type: Type, parameterAnnotations: Array<Annotation>,
        methodAnnotations: Array<Annotation>, retrofit: Retrofit
    ): Converter<*, RequestBody> {
        val serializer = serializer(type)
        val mediaType = MediaType.parse("application/json; charset=utf-8")
        return Converter<Any, RequestBody> { value ->
            RequestBody.create(mediaType, json.encodeToString(serializer, value))
        }
    }
}

/** Jelly Bean supports TLS 1.2 but leaves it disabled on new client sockets. */
private class Tls12SocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
    private fun enableTls(socket: Socket): Socket {
        (socket as SSLSocket).enabledProtocols = arrayOf("TLSv1.2")
        return socket
    }

    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
    override fun createSocket(): Socket = enableTls(delegate.createSocket())
    override fun createSocket(s: Socket, h: String, p: Int, close: Boolean): Socket =
        enableTls(delegate.createSocket(s, h, p, close))
    override fun createSocket(h: String, p: Int): Socket = enableTls(delegate.createSocket(h, p))
    override fun createSocket(h: String, p: Int, l: InetAddress, q: Int): Socket =
        enableTls(delegate.createSocket(h, p, l, q))
    override fun createSocket(h: InetAddress, p: Int): Socket = enableTls(delegate.createSocket(h, p))
    override fun createSocket(h: InetAddress, p: Int, l: InetAddress, q: Int): Socket =
        enableTls(delegate.createSocket(h, p, l, q))
}
