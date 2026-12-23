package io.github.xzawed.keycloak

import java.io.IOException
import java.util.Properties

/**
 * 이 SDK 의 모든 요청(auth · admin 레인)이 싣는 `User-Agent` — `keycloak-sdk-kotlin/<판>`. 시스템 속성 `http.agent` 가 있으면
 * `HttpURLConnection` 처럼 그 값이 앞에 온다(그 클래스처럼 처음에 한 번 읽는다). Java SDK 의 `core.UserAgent` 와 같은 규칙이다.
 */
internal object UserAgent {
    private const val NAME = "keycloak-sdk-kotlin"
    private val VERSION = Regex("[0-9][0-9A-Za-z.+-]*")

    val value: String = of(System.getProperty("http.agent"), version())

    fun of(
        agent: String?,
        version: String?,
    ): String {
        val product = if (version != null && VERSION.matches(version)) "$NAME/$version" else NAME
        return if (agent.isNullOrBlank()) product else "$agent $product"
    }

    // 판을 모를 뿐이면(다시 싼 jar 가 리소스를 잃었을 때) 이름만 싣는다 — 요청은 나가야 한다
    private fun version(): String? =
        try {
            UserAgent::class.java.getResourceAsStream("version.properties")?.use {
                Properties().apply { load(it) }.getProperty("version")
            }
        } catch (_: IOException) {
            null
        }
}
