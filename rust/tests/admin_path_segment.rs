//! admin 파사드의 경로 조각 — 묶음 w (봉인 규칙 `rule-path-segment`).
//!
//! 호출자 값(id · 역할 이름 · realm 이름)을 경로에 넣는 메서드 — 규칙의 열다섯(get · update · delete × users · clients ·
//! groups · roles · realms) 중 rust 파사드에 있는 열넷. ⚠️ `get_realm()` 은 인자가 없다 — 설정된 realm 을 읽고(규칙 밖),
//! realm 을 이름으로 읽는 파사드 메서드는 없다. 관계 메서드 스물둘(역할 매핑 · 그룹 멤버십 · 클라이언트 역할 · 시크릿 · 자격
//! 증명 · 세션 — 조각 자리 서른하나)도 같은 둘을 잰다:
//!   (a) `.` · `..` 는 요청을 보내기 전에 거부한다 — `KeycloakError::Transport`, 문구 `admin request failed: a path segment
//!       cannot be "." or ".."`. 고치기 전에는 reqwest 의 URL 파서가 점 조각을 풀어 `delete_user("..")` 가
//!       `DELETE /admin/realms/<realm>/` 로 나갔고, Keycloak 26.6 은 그것에 204 로 답하며 realm 을 지웠다.
//!   (b) 그 밖의 값은 한 조각이다 — UTF-8 바이트 중 unreserved(`A-Z a-z 0-9 - . _ ~`) 밖은 전부 대문자 `%XX`. 고치기 전의
//!       인코더는 crate 의 집합이라 `\` · `;` 등을 그대로 두었고, URL 파서는 `\` 를 `/` 로 읽는다.
//!
//! 서버가 받은 **날** 요청 대상(요청 줄 그대로 — 원시 TCP 서버)을 비교한다. wiremock 의 `Request::url` 은 다시 파싱한 URL
//! 이라(점 조각 · `%2E%2E` 를 푼다) 바로 이 결함을 숨긴다.

#![allow(deprecated)] // 폐기된 `new` 는 2.0 까지 지원한다 — `with_http_builder` 는 `http_builder_ctors.rs` 가 잰다

use async_trait::async_trait;
use keycloak_sdk::types::{
    ClientRepresentation, GroupRepresentation, RealmRepresentation, RoleRepresentation,
    UserRepresentation,
};
use keycloak_sdk::{AdminClient, KeycloakConfig, KeycloakError, TokenProvider, reqwest};
use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream};
use std::sync::atomic::{AtomicUsize, Ordering::Relaxed};
use std::sync::{Arc, Mutex};
use std::time::Duration;

const REFUSAL: &str = "admin request failed: a path segment cannot be \".\" or \"..\"";

/// 값 → 보내야 할 조각.
const ENCODED: [(&str, &str); 7] = [
    ("a/b?c#d e%f", "a%2Fb%3Fc%23d%20e%25f"),
    ("é", "%C3%A9"),
    ("x\\..\\..", "x%5C..%5C.."),
    (".%2E", ".%252E"),
    ("%2E%2E", "%252E%252E"),
    (";", "%3B"),
    ("...", "..."),
];

/// 토큰을 몇 번 받았는지 센다 — 거부는 토큰도 받지 않는다.
struct Stub(Arc<AtomicUsize>);
#[async_trait]
impl TokenProvider for Stub {
    async fn access_token(&self) -> Result<String, KeycloakError> {
        self.0.fetch_add(1, Relaxed);
        Ok("AT".to_string())
    }
}

/// 원시 TCP 서버 — 받은 요청 줄마다 `<메서드> <날 대상>` 을 적고, GET 은 JSON 객체 200, 그 밖은 204 로 답한 뒤 닫는다.
struct Server {
    url: String,
    seen: Arc<Mutex<Vec<String>>>,
}

fn handle(mut s: TcpStream, seen: &Mutex<Vec<String>>) {
    let mut buf = Vec::new();
    let mut tmp = [0u8; 4096];
    let head_end = loop {
        if let Some(i) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break i + 4;
        }
        match s.read(&mut tmp) {
            Ok(0) | Err(_) => return,
            Ok(n) => buf.extend_from_slice(&tmp[..n]),
        }
    };
    let head = String::from_utf8_lossy(&buf[..head_end]).into_owned();
    let declared = head
        .lines()
        .find_map(|l| {
            let (name, value) = l.split_once(':')?;
            name.eq_ignore_ascii_case("content-length")
                .then(|| value.trim().parse::<usize>().ok())?
        })
        .unwrap_or(0);
    while buf.len() < head_end + declared {
        match s.read(&mut tmp) {
            Ok(0) | Err(_) => return,
            Ok(n) => buf.extend_from_slice(&tmp[..n]),
        }
    }
    let line = head.lines().next().unwrap_or_default();
    let mut parts = line.split(' ');
    let (method, target) = (
        parts.next().unwrap_or_default(),
        parts.next().unwrap_or_default(),
    );
    seen.lock().unwrap().push(format!("{method} {target}"));
    // 관계의 목록 GET 은 배열이다 — 조각은 인코딩돼 `?` 가 날것으로 없다.
    let list = target.ends_with("/role-mappings/realm")
        || target.contains("/role-mappings/clients/")
        || target.contains("/roles?")
        || target.ends_with("/credentials")
        || target.ends_with("/sessions")
        || target.contains("/groups?")
        || target.contains("/members?");
    let reply = if method == "GET" && list {
        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n[]"
    } else if method == "GET" || target.ends_with("/client-secret") {
        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 10\r\nConnection: close\r\n\r\n{\"id\":\"x\"}"
    } else {
        "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
    };
    let _ = s.write_all(reply.as_bytes());
    let _ = s.flush();
}

fn serve() -> Server {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    std::thread::spawn(move || {
        for s in listener.incoming().flatten() {
            handle(s, &log);
        }
    });
    Server { url, seen }
}

fn admin_at(url: &str, tokens: Arc<AtomicUsize>) -> AdminClient {
    let config = KeycloakConfig::new(url, "r", "it-client").unwrap();
    let http = reqwest::Client::builder()
        .timeout(Duration::from_secs(5))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .unwrap();
    AdminClient::new(&config, http, Arc::new(Stub(tokens)))
}

/// 열네 메서드.
#[derive(Clone, Copy, Debug)]
enum Method {
    GetUser,
    UpdateUser,
    DeleteUser,
    GetClient,
    UpdateClient,
    DeleteClient,
    GetGroup,
    UpdateGroup,
    DeleteGroup,
    GetRole,
    UpdateRole,
    DeleteRole,
    UpdateRealm,
    DeleteRealm,
}

const METHODS: [Method; 14] = [
    Method::GetUser,
    Method::UpdateUser,
    Method::DeleteUser,
    Method::GetClient,
    Method::UpdateClient,
    Method::DeleteClient,
    Method::GetGroup,
    Method::UpdateGroup,
    Method::DeleteGroup,
    Method::GetRole,
    Method::UpdateRole,
    Method::DeleteRole,
    Method::UpdateRealm,
    Method::DeleteRealm,
];

/// 그 메서드의 동사와 조각 앞의 경로.
fn shape(m: Method) -> (&'static str, &'static str) {
    match m {
        Method::GetUser => ("GET", "/admin/realms/r/users/"),
        Method::UpdateUser => ("PUT", "/admin/realms/r/users/"),
        Method::DeleteUser => ("DELETE", "/admin/realms/r/users/"),
        Method::GetClient => ("GET", "/admin/realms/r/clients/"),
        Method::UpdateClient => ("PUT", "/admin/realms/r/clients/"),
        Method::DeleteClient => ("DELETE", "/admin/realms/r/clients/"),
        Method::GetGroup => ("GET", "/admin/realms/r/groups/"),
        Method::UpdateGroup => ("PUT", "/admin/realms/r/groups/"),
        Method::DeleteGroup => ("DELETE", "/admin/realms/r/groups/"),
        Method::GetRole => ("GET", "/admin/realms/r/roles/"),
        Method::UpdateRole => ("PUT", "/admin/realms/r/roles/"),
        Method::DeleteRole => ("DELETE", "/admin/realms/r/roles/"),
        Method::UpdateRealm => ("PUT", "/admin/realms/"),
        Method::DeleteRealm => ("DELETE", "/admin/realms/"),
    }
}

/// 부른다 — update 는 그 파사드가 받는 가장 작은 표현(`Default`)이다.
async fn call(a: &AdminClient, m: Method, v: &str) -> Result<(), KeycloakError> {
    match m {
        Method::GetUser => a.get_user(v).await.map(drop),
        Method::UpdateUser => a.update_user(v, UserRepresentation::default()).await,
        Method::DeleteUser => a.delete_user(v).await,
        Method::GetClient => a.get_client(v).await.map(drop),
        Method::UpdateClient => a.update_client(v, ClientRepresentation::default()).await,
        Method::DeleteClient => a.delete_client(v).await,
        Method::GetGroup => a.get_group(v).await.map(drop),
        Method::UpdateGroup => a.update_group(v, GroupRepresentation::default()).await,
        Method::DeleteGroup => a.delete_group(v).await,
        Method::GetRole => a.get_role(v).await.map(drop),
        Method::UpdateRole => a.update_role(v, RoleRepresentation::default()).await,
        Method::DeleteRole => a.delete_role(v).await,
        Method::UpdateRealm => a.update_realm(v, RealmRepresentation::default()).await,
        Method::DeleteRealm => a.delete_realm(v).await,
    }
}

/// 한 호출 동안 서버가 받은 admin 요청.
fn admin_requests(server: &Server, from: usize) -> Vec<String> {
    server.seen.lock().unwrap()[from..]
        .iter()
        .filter(|line| {
            line.split(' ')
                .nth(1)
                .is_some_and(|t| t.starts_with("/admin"))
        })
        .cloned()
        .collect()
}

/// (a) `.` · `..` — 열네 메서드 × 둘. 칸마다 `Transport` 의 그 문구 · 토큰 0 · admin 요청 0.
#[tokio::test]
async fn dot_segments_are_refused_before_any_request() {
    let server = serve();
    let tokens = Arc::new(AtomicUsize::new(0));
    let a = admin_at(&server.url, tokens.clone());
    let mut wrong = Vec::new();
    for m in METHODS {
        for value in [".", ".."] {
            let (seen_before, tokens_before) =
                (server.seen.lock().unwrap().len(), tokens.load(Relaxed));
            let got = call(&a, m, value).await;
            let sent = admin_requests(&server, seen_before);
            let refused = matches!(&got, Err(KeycloakError::Transport(msg)) if msg == REFUSAL);
            if !refused || !sent.is_empty() || tokens.load(Relaxed) != tokens_before {
                wrong.push(format!(
                    "{m:?}({value:?}): {got:?} · admin requests {sent:?}"
                ));
            }
        }
    }
    assert!(
        wrong.is_empty(),
        "{} cell(s) wrong:\n{}",
        wrong.len(),
        wrong.join("\n")
    );
}

/// (b) 그 밖의 값 — 열네 메서드 × 일곱. 칸마다 성공 · 그 동사로 `<경로><조각>` 하나.
#[tokio::test]
async fn other_values_go_as_one_encoded_segment() {
    let server = serve();
    let a = admin_at(&server.url, Arc::new(AtomicUsize::new(0)));
    let mut wrong = Vec::new();
    for m in METHODS {
        let (verb, prefix) = shape(m);
        for (value, segment) in ENCODED {
            let seen_before = server.seen.lock().unwrap().len();
            let got = call(&a, m, value).await;
            let sent = admin_requests(&server, seen_before);
            let want = vec![format!("{verb} {prefix}{segment}")];
            if got.is_err() || sent != want {
                wrong.push(format!(
                    "{m:?}({value:?}): {got:?} · admin requests {sent:?} · want {want:?}"
                ));
            }
        }
    }
    assert!(
        wrong.is_empty(),
        "{} cell(s) wrong:\n{}",
        wrong.len(),
        wrong.join("\n")
    );
}

#[test]
fn the_table_is_fourteen_methods_by_two_refused_and_seven_encoded_values() {
    assert_eq!((METHODS.len(), ENCODED.len()), (14, 7));
}

// ── 관계(역할 매핑 · 그룹 멤버십) — 조각이 경로 가운데에 있고 꼬리가 붙는다 ──

/// 관계 메서드 스물둘의 조각 자리 서른하나 — 값 둘을 받는 메서드는 자리마다 한 행이다(`join_group` 은 사용자 · 그룹). 잰
/// 자리가 아닌 쪽은 평범한 값(`u` · `g` · `c` · `n` · `k`)이다.
#[derive(Clone, Copy, Debug)]
enum Relation {
    UserRealmRoles,
    AddUserRealmRoles,
    RemoveUserRealmRoles,
    UserGroups,
    JoinGroupUser,
    JoinGroupGroup,
    LeaveGroupUser,
    LeaveGroupGroup,
    GroupMembers,
    ClientRoles,
    GetClientRoleClient,
    GetClientRoleName,
    CreateClientRole,
    UpdateClientRoleClient,
    UpdateClientRoleName,
    DeleteClientRoleClient,
    DeleteClientRoleName,
    GetClientSecret,
    RegenerateClientSecret,
    UserClientRolesUser,
    UserClientRolesClient,
    AddUserClientRolesUser,
    AddUserClientRolesClient,
    RemoveUserClientRolesUser,
    RemoveUserClientRolesClient,
    ResetUserPassword,
    UserCredentials,
    DeleteUserCredentialUser,
    DeleteUserCredentialCredential,
    UserSessions,
    LogoutUser,
}

const RELATIONS: [Relation; 31] = [
    Relation::UserRealmRoles,
    Relation::AddUserRealmRoles,
    Relation::RemoveUserRealmRoles,
    Relation::UserGroups,
    Relation::JoinGroupUser,
    Relation::JoinGroupGroup,
    Relation::LeaveGroupUser,
    Relation::LeaveGroupGroup,
    Relation::GroupMembers,
    Relation::ClientRoles,
    Relation::GetClientRoleClient,
    Relation::GetClientRoleName,
    Relation::CreateClientRole,
    Relation::UpdateClientRoleClient,
    Relation::UpdateClientRoleName,
    Relation::DeleteClientRoleClient,
    Relation::DeleteClientRoleName,
    Relation::GetClientSecret,
    Relation::RegenerateClientSecret,
    Relation::UserClientRolesUser,
    Relation::UserClientRolesClient,
    Relation::AddUserClientRolesUser,
    Relation::AddUserClientRolesClient,
    Relation::RemoveUserClientRolesUser,
    Relation::RemoveUserClientRolesClient,
    Relation::ResetUserPassword,
    Relation::UserCredentials,
    Relation::DeleteUserCredentialUser,
    Relation::DeleteUserCredentialCredential,
    Relation::UserSessions,
    Relation::LogoutUser,
];

/// 그 자리에 `seg` 가 들어간 요청 줄(동사 · 날 대상).
fn relation_target(r: Relation, seg: &str) -> String {
    match r {
        Relation::UserRealmRoles => format!("GET /admin/realms/r/users/{seg}/role-mappings/realm"),
        Relation::AddUserRealmRoles => {
            format!("POST /admin/realms/r/users/{seg}/role-mappings/realm")
        }
        Relation::RemoveUserRealmRoles => {
            format!("DELETE /admin/realms/r/users/{seg}/role-mappings/realm")
        }
        Relation::UserGroups => format!("GET /admin/realms/r/users/{seg}/groups?first=0&max=1"),
        Relation::JoinGroupUser => format!("PUT /admin/realms/r/users/{seg}/groups/g"),
        Relation::JoinGroupGroup => format!("PUT /admin/realms/r/users/u/groups/{seg}"),
        Relation::LeaveGroupUser => format!("DELETE /admin/realms/r/users/{seg}/groups/g"),
        Relation::LeaveGroupGroup => format!("DELETE /admin/realms/r/users/u/groups/{seg}"),
        Relation::GroupMembers => format!("GET /admin/realms/r/groups/{seg}/members?first=0&max=1"),
        Relation::ClientRoles => format!("GET /admin/realms/r/clients/{seg}/roles?first=0&max=1"),
        Relation::GetClientRoleClient => format!("GET /admin/realms/r/clients/{seg}/roles/n"),
        Relation::GetClientRoleName => format!("GET /admin/realms/r/clients/c/roles/{seg}"),
        Relation::CreateClientRole => format!("POST /admin/realms/r/clients/{seg}/roles"),
        Relation::UpdateClientRoleClient => format!("PUT /admin/realms/r/clients/{seg}/roles/n"),
        Relation::UpdateClientRoleName => format!("PUT /admin/realms/r/clients/c/roles/{seg}"),
        Relation::DeleteClientRoleClient => format!("DELETE /admin/realms/r/clients/{seg}/roles/n"),
        Relation::DeleteClientRoleName => format!("DELETE /admin/realms/r/clients/c/roles/{seg}"),
        Relation::GetClientSecret => format!("GET /admin/realms/r/clients/{seg}/client-secret"),
        Relation::RegenerateClientSecret => {
            format!("POST /admin/realms/r/clients/{seg}/client-secret")
        }
        Relation::UserClientRolesUser => {
            format!("GET /admin/realms/r/users/{seg}/role-mappings/clients/c")
        }
        Relation::UserClientRolesClient => {
            format!("GET /admin/realms/r/users/u/role-mappings/clients/{seg}")
        }
        Relation::AddUserClientRolesUser => {
            format!("POST /admin/realms/r/users/{seg}/role-mappings/clients/c")
        }
        Relation::AddUserClientRolesClient => {
            format!("POST /admin/realms/r/users/u/role-mappings/clients/{seg}")
        }
        Relation::RemoveUserClientRolesUser => {
            format!("DELETE /admin/realms/r/users/{seg}/role-mappings/clients/c")
        }
        Relation::RemoveUserClientRolesClient => {
            format!("DELETE /admin/realms/r/users/u/role-mappings/clients/{seg}")
        }
        Relation::ResetUserPassword => format!("PUT /admin/realms/r/users/{seg}/reset-password"),
        Relation::UserCredentials => format!("GET /admin/realms/r/users/{seg}/credentials"),
        Relation::DeleteUserCredentialUser => {
            format!("DELETE /admin/realms/r/users/{seg}/credentials/k")
        }
        Relation::DeleteUserCredentialCredential => {
            format!("DELETE /admin/realms/r/users/u/credentials/{seg}")
        }
        Relation::UserSessions => format!("GET /admin/realms/r/users/{seg}/sessions"),
        Relation::LogoutUser => format!("POST /admin/realms/r/users/{seg}/logout"),
    }
}

async fn call_relation(a: &AdminClient, r: Relation, v: &str) -> Result<(), KeycloakError> {
    match r {
        Relation::UserRealmRoles => a.user_realm_roles(v).await.map(drop),
        Relation::AddUserRealmRoles => a.add_user_realm_roles(v, Vec::new()).await,
        Relation::RemoveUserRealmRoles => a.remove_user_realm_roles(v, Vec::new()).await,
        Relation::UserGroups => a.user_groups(v, 0, 1).await.map(drop),
        Relation::JoinGroupUser => a.join_group(v, "g").await,
        Relation::JoinGroupGroup => a.join_group("u", v).await,
        Relation::LeaveGroupUser => a.leave_group(v, "g").await,
        Relation::LeaveGroupGroup => a.leave_group("u", v).await,
        Relation::GroupMembers => a.group_members(v, 0, 1).await.map(drop),
        Relation::ClientRoles => a.client_roles(v, 0, 1).await.map(drop),
        Relation::GetClientRoleClient => a.get_client_role(v, "n").await.map(drop),
        Relation::GetClientRoleName => a.get_client_role("c", v).await.map(drop),
        Relation::CreateClientRole => a.create_client_role(v, RoleRepresentation::default()).await,
        Relation::UpdateClientRoleClient => {
            a.update_client_role(v, "n", RoleRepresentation::default())
                .await
        }
        Relation::UpdateClientRoleName => {
            a.update_client_role("c", v, RoleRepresentation::default())
                .await
        }
        Relation::DeleteClientRoleClient => a.delete_client_role(v, "n").await,
        Relation::DeleteClientRoleName => a.delete_client_role("c", v).await,
        Relation::GetClientSecret => a.get_client_secret(v).await.map(drop),
        Relation::RegenerateClientSecret => a.regenerate_client_secret(v).await.map(drop),
        Relation::UserClientRolesUser => a.user_client_roles(v, "c").await.map(drop),
        Relation::UserClientRolesClient => a.user_client_roles("u", v).await.map(drop),
        Relation::AddUserClientRolesUser => a.add_user_client_roles(v, "c", Vec::new()).await,
        Relation::AddUserClientRolesClient => a.add_user_client_roles("u", v, Vec::new()).await,
        Relation::RemoveUserClientRolesUser => a.remove_user_client_roles(v, "c", Vec::new()).await,
        Relation::RemoveUserClientRolesClient => {
            a.remove_user_client_roles("u", v, Vec::new()).await
        }
        Relation::ResetUserPassword => a.reset_user_password(v, "pw", false).await,
        Relation::UserCredentials => a.user_credentials(v).await.map(drop),
        Relation::DeleteUserCredentialUser => a.delete_user_credential(v, "k").await,
        Relation::DeleteUserCredentialCredential => a.delete_user_credential("u", v).await,
        Relation::UserSessions => a.user_sessions(v).await.map(drop),
        Relation::LogoutUser => a.logout_user(v).await,
    }
}

/// (a) · (b) 를 관계 자리 서른하나에 — 점 조각은 토큰도 요청도 없이 그 문구로 거부되고, 그 밖의 값은 한 조각이다.
#[tokio::test]
async fn relation_path_segments_are_refused_or_encoded() {
    let server = serve();
    let tokens = Arc::new(AtomicUsize::new(0));
    let a = admin_at(&server.url, tokens.clone());
    let mut wrong = Vec::new();
    for r in RELATIONS {
        for value in [".", ".."] {
            let (seen_before, tokens_before) =
                (server.seen.lock().unwrap().len(), tokens.load(Relaxed));
            let got = call_relation(&a, r, value).await;
            let sent = admin_requests(&server, seen_before);
            let refused = matches!(&got, Err(KeycloakError::Transport(msg)) if msg == REFUSAL);
            if !refused || !sent.is_empty() || tokens.load(Relaxed) != tokens_before {
                wrong.push(format!(
                    "{r:?}({value:?}): {got:?} · admin requests {sent:?}"
                ));
            }
        }
        for (value, segment) in ENCODED {
            let seen_before = server.seen.lock().unwrap().len();
            let got = call_relation(&a, r, value).await;
            let sent = admin_requests(&server, seen_before);
            let want = vec![relation_target(r, segment)];
            if got.is_err() || sent != want {
                wrong.push(format!(
                    "{r:?}({value:?}): {got:?} · admin requests {sent:?} · want {want:?}"
                ));
            }
        }
    }
    assert!(
        wrong.is_empty(),
        "{} cell(s) wrong:\n{}",
        wrong.len(),
        wrong.join("\n")
    );
}
