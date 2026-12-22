package io.github.xzawed.keycloak.admin;

import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.PUT;

/**
 * 한 사용자의 한 그룹 가입 — {@code …/users/<사용자 조각>/groups/<그룹 조각>} 에 겨눈 admin-client 프록시({@link AdminPath#items} 가
 * 짓는다). admin-client 의 {@code UserResource.joinGroup(String)} · {@code leaveGroup(String)} 은 그룹 id 를 {@code @PathParam} 으로
 * 채우고 RESTEasy 가 그것을 다시 인코딩한다({@link AdminPath} 머리 주석 — {@code %} 이중 인코딩 · sub-delims 날것). 그래서 두 조각 모두
 * SDK 가 {@link AdminPath#segment} 로 짓고, 이 인터페이스의 경로 없는 메서드가 그 URL 로 보낸다. 본문은 없다 — Keycloak 의 그
 * 엔드포인트({@code PUT|DELETE /users/{id}/groups/{groupId}})는 본문을 받지 않는다.
 *
 * <p>패키지 전용이다 — 공개 API 가 아니고 상태가 없다(파사드가 쥐는 것은 이것을 짓는 {@link AdminPath#items} 의 함수다).
 */
interface GroupMembership {
  /** {@code PUT} — 가입. */
  @PUT
  void join();

  /** {@code DELETE} — 탈퇴. */
  @DELETE
  void leave();
}
