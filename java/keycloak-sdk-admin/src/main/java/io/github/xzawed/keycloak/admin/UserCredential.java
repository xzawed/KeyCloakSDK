package io.github.xzawed.keycloak.admin;

import jakarta.ws.rs.DELETE;

/**
 * 한 사용자의 한 자격 — {@code …/users/<사용자 조각>/credentials/<자격 조각>} 에 겨눈 admin-client 프록시({@link AdminPath#items} 가
 * 짓는다). admin-client 의 {@code UserResource.removeCredential(String)} 은 자격 id 를 {@code @PathParam} 으로 채운다 —
 * {@link GroupMembership} 와 같은 까닭으로 부르지 않는다. 패키지 전용이고 상태가 없다.
 */
interface UserCredential {
  /** {@code DELETE} — 그 자격을 지운다. 본문은 없다. */
  @DELETE
  void remove();
}
