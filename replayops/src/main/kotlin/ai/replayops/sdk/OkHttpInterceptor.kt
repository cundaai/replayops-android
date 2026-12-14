package ai.replayops.sdk

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * Adds network capture to an OkHttp client:
 *
 * ```kotlin
 * OkHttpClient.Builder().addInterceptor(ReplayOpsInterceptor()).build()
 * ```
 *
 * OkHttp is a `compileOnly` dependency — apps that don't use it never load this
 * class, and apps that do keep their own version. A failed call is recorded as
 * status 0 with the reason, which on native always counts as a real failure.
 */
class ReplayOpsInterceptor : Interceptor {
  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    val startedAt = System.currentTimeMillis()
    try {
      val response = chain.proceed(request)
      NetworkCapture.record(
        request.method,
        request.url.toString(),
        response.code,
        System.currentTimeMillis() - startedAt,
      )
      return response
    } catch (e: IOException) {
      NetworkCapture.record(
        request.method,
        request.url.toString(),
        0,
        System.currentTimeMillis() - startedAt,
        e.message ?: e::class.java.simpleName,
      )
      throw e
    }
  }
}
