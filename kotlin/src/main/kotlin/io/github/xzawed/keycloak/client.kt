package io.github.xzawed.keycloak

import io.github.xzawed.keycloak.admin.AdminClient

// client.kt — KeycloakClient: 8언어 §4 결합 규칙의 Kotlin 구현부(통합 진입점 파사드). auth(AuthClient)는
// 즉시 생성(네트워크 없음 — OidcEndpoints 조립만), admin(AdminClient)은 최초 접근까지 지연 생성한다(잠금 하나 —
// 아래 ⚠️) — admin은 KeycloakBuilder로 실 JAX-RS 클라이언트를 만들고 client-credentials
// 그랜트로 토큰 라이프사이클을 자체 관리하므로, 인증 흐름만 쓰는 소비자에게 불필요한 admin 자원 생성을
// 강제하지 않는다.
//
// ⚠️ 부록(§kotlin-idioms)의 파사드 스니펫은 `AdminClient(config, ClientCredentialsTokenProvider(config))`처럼
// admin에 전용 TokenProvider를 주입하는 형태를 보이지만, 실제 T8 `AdminClient`(Java `keycloak-sdk-admin` 동형)는
// 그런 생성자를 제공하지 않는다 — admin은 KeycloakBuilder 내장 client-credentials 그랜트로 자체 토큰을
// 관리하고 `TokenProvider`를 직접 소비하지 않는다(admin/AdminClient.kt 코멘트 참고 — admin은 auth를 직접
// 알지 못한다, §4). 공개 보조생성자 `AdminClient(config)`(내부에서 KeycloakBuilder + resteasy 타임아웃까지
// 이미 조립)를 그대로 재사용한다 — 별도 팩토리 추가는 불필요했다. `tokenprovider.kt`의
// `ClientCredentialsTokenProvider`는 §4 계약을 보이는 독립 유틸리티로 남는다(T5에서 이미 자체 테스트됨) —
// 이 파사드가 admin에 직접 배선하지는 않는다.
// ⚠️ admin 은 `lazy` 가 아니라 잠금 하나 + 닫힘 표시다 — `lazy` 의 `isInitialized()` 는 다른 스레드가 짓는 중이면 거짓이라
// close() 가 그 admin 을 놓쳤고(누수), 닫은 뒤 접근은 새 admin 을 지었다. 짓기와 close() 가 같은 잠금이라 close() 는 짓는 중인
// admin 을 기다렸다가 닫는다(ClientTest 「admin after close」).
public class KeycloakClient internal constructor(
    public val config: KeycloakConfig,
    public val auth: AuthClient,
    private val adminFactory: () -> AdminClient,
) : AutoCloseable {
    private val lock = Any()

    // 아래 둘은 lock 아래에서만 읽고 쓴다.
    private var adminInstance: AdminClient? = null
    private var closed = false

    /**
     * Admin API facade. Created on first access (thread-safe — concurrent first accesses build one admin).
     *
     * @throws IllegalStateException after [close] — a closed client neither builds a new admin (nothing would close it)
     *   nor hands out the one it closed.
     */
    public val admin: AdminClient
        get() =
            synchronized(lock) {
                check(!closed) { "KeycloakClient is closed" }
                adminInstance ?: adminFactory().also { adminInstance = it }
            }

    /** admin 이 이미 지어졌는지 — close() 가 쓰는 판단 그대로다(시험이 관측하는 것이 운영의 판단과 갈리지 않는다). */
    internal fun isAdminInitialized(): Boolean = synchronized(lock) { adminInstance != null }

    /**
     * Releases the auth resources and (if it has ever been accessed) the admin resources. **It does not force admin
     * to initialize** — if close() realized an admin that was never accessed, it would force a consumer that uses
     * only the authentication flow into an unnecessary KeycloakBuilder resource creation (and its own close cost).
     * An admin being built on another thread while close() runs is waited for and closed. Idempotent — a second call
     * does nothing. Afterwards [admin] throws [IllegalStateException]; [auth] stays available (token validation keeps
     * working after close).
     */
    override fun close() {
        val toClose =
            synchronized(lock) {
                if (closed) return
                closed = true
                adminInstance
            }
        auth.close()
        toClose?.close()
    }

    public companion object {
        /** Production entry point — creates auth eagerly and defers admin until first access. */
        public fun create(config: KeycloakConfig): KeycloakClient = KeycloakClient(config, AuthClient(config), ConfiguredAdmin(config))
    }
}

// create() 의 admin 팩토리 — 람다가 아니라 이름 있는 클래스다. 파사드가 이것을 필드로 쥐므로 FacadeDumpTest 의 걷기가 닿고,
// HostilePathMatrixTest 가 닿은 타입을 이름으로 다시 읽는다 — 람다의 숨은 클래스(`…$$Lambda/0x…`)는 그 이름으로 읽히지 않는다
// (실측: ClassNotFoundException — Java `AdminPath.Items` 와 같은 함정).
private class ConfiguredAdmin(
    private val config: KeycloakConfig,
) : () -> AdminClient {
    override fun invoke(): AdminClient = AdminClient(config)
}
