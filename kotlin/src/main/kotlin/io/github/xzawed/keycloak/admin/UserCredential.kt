package io.github.xzawed.keycloak.admin

import jakarta.ws.rs.DELETE

// UserCredential.kt — 한 사용자의 한 자격(Java `UserCredential` 동형). `…/users/<사용자 조각>/credentials/<자격 조각>` 에 겨눈 admin-client
// 프록시이고 adminItems 가 짓는다. admin-client 의 `UserResource.removeCredential(String)` 은 자격 id 를 `@PathParam` 으로 채운다 —
// GroupMembership 과 같은 까닭으로 부르지 않는다. internal 이고 상태가 없다.
internal interface UserCredential {
    // DELETE — 그 자격을 지운다. 본문은 없다.
    @DELETE
    fun remove()
}
