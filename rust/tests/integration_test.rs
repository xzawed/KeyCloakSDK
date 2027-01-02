//! 실제 Keycloak 26.6 E2E (testcontainers). 실행:
//!   cargo test --test integration_test -- --ignored --nocapture   (Docker 필요)
//!
//! `full_flow` — 5 admin 리소스 전부 커버 — client-credentials → validate(실 JWKS·RS256 강화) →
//! introspect → user/client/role/group CRUD(+ delete 후 조회 → NotFound) → 관계(역할 매핑 · 그룹 멤버십) → raw() 스모크 → realm
//! CRUD(master-admin).
//! `for_realm_manages_a_second_realm` — master 의 서비스 계정이 `for_realm` 으로 it-realm 의 사용자를 만들고 읽고 지운다.
//! `client_roles_credentials_and_sessions` — 클라이언트 역할 · 시크릿 · 비밀번호 · 자격 증명 · 세션(파사드 메서드 열다섯).
//! `code_exchange` — 브라우저 없는 로그인으로 받은 **실서버의** 인가 코드를 교환한다(nonce·서명·재사용).
//! SDK 소스는 수정하지 않는다(공개 API만 소비). 실 KC로 버그 발견 시 보고.

mod browser_login;

use async_trait::async_trait;
use browser_login::{browser_login, prefilled_username};
use keycloak::prelude::reqwest;
use keycloak::types::{
    ClientRepresentation, GroupRepresentation, RealmRepresentation, RoleRepresentation,
    UserRepresentation,
};
use keycloak_sdk::error::Result as SdkResult;
use keycloak_sdk::jwks::JwksStore;
use keycloak_sdk::{
    AdminClient, AdminError, AuthClient, AuthorizationRequest, ClientCredentialsTokenProvider,
    JwtValidator, KeycloakClient, KeycloakConfig, KeycloakError, OidcEndpoints, TokenProvider,
    TokenSet,
};
use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;
use std::time::Duration;
use testcontainers::core::{IntoContainerPort, WaitFor};
use testcontainers::runners::AsyncRunner;
use testcontainers::{ContainerAsync, GenericImage, ImageExt};

/// 테스트 전용 master-admin 토큰 소스 — master realm의 `admin-cli`에 password grant(admin/admin).
/// `POST /admin/realms`(신규 realm 생성)는 master-realm 전용이므로 realm 서비스계정으로는 403이다.
/// (C# 자매 `MasterPasswordTokenSource`와 동형 — 매 호출 발급, 캐시 불필요.)
struct MasterTokenProvider {
    token_url: String,
    http: reqwest::Client,
}

impl MasterTokenProvider {
    fn new(base: &str) -> Self {
        Self {
            token_url: format!("{base}/realms/master/protocol/openid-connect/token"),
            http: reqwest::Client::new(),
        }
    }
}

#[async_trait]
impl TokenProvider for MasterTokenProvider {
    async fn access_token(&self) -> SdkResult<String> {
        let params = [
            ("grant_type", "password"),
            ("client_id", "admin-cli"),
            ("username", "admin"),
            ("password", "admin"),
        ];
        let resp = self
            .http
            .post(&self.token_url)
            .form(&params)
            .send()
            .await
            .map_err(|e| KeycloakError::Transport(format!("master token request: {e}")))?;
        let status = resp.status();
        let body: serde_json::Value = resp
            .json()
            .await
            .map_err(|e| KeycloakError::Transport(format!("master token body: {e}")))?;
        if !status.is_success() {
            return Err(KeycloakError::Auth {
                message: "master password grant failed".into(),
                oauth_error: body
                    .get("error")
                    .and_then(|v| v.as_str())
                    .map(str::to_string),
            });
        }
        body.get("access_token")
            .and_then(|v| v.as_str())
            .map(str::to_string)
            .ok_or_else(|| KeycloakError::Auth {
                message: "master token response missing access_token".into(),
                oauth_error: None,
            })
    }
}

/// master realm 의 부트스트랩 관리자 서비스 계정 — `for_realm_manages_a_second_realm` 이 쓴다.
const MASTER_CLIENT_ID: &str = "rust-it-master-admin";
const MASTER_CLIENT_SECRET: &str = "rust-it-master-secret";

/// KC 26.6 기동 — it-realm import(`--import-realm` + copy_to) 후 매핑된 호스트 포트로 base URL 조립.
async fn start_keycloak() -> (ContainerAsync<GenericImage>, String) {
    let realm = std::fs::read("tests/testdata/it-realm-realm.json")
        .expect("realm import json must exist at tests/testdata/it-realm-realm.json");
    let container = GenericImage::new("quay.io/keycloak/keycloak", "26.6")
        .with_exposed_port(8080.tcp())
        .with_wait_for(WaitFor::message_on_stdout("Listening on:"))
        .with_env_var("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
        .with_env_var("KC_BOOTSTRAP_ADMIN_PASSWORD", "admin")
        .with_env_var("KC_BOOTSTRAP_ADMIN_CLIENT_ID", MASTER_CLIENT_ID)
        .with_env_var("KC_BOOTSTRAP_ADMIN_CLIENT_SECRET", MASTER_CLIENT_SECRET)
        .with_env_var("KC_HEALTH_ENABLED", "true")
        .with_cmd(["start-dev", "--import-realm"])
        .with_copy_to("/opt/keycloak/data/import/it-realm-realm.json", realm)
        // ⚠️ 기본 60초는 Docker 가 붐비면 모자란다 — 다른 KC 컨테이너 넷과 함께 뜰 때
        // `WaitContainer(StartupTimeout)` 로 죽었다(실측). 그 실패는 SDK 가 아니라 계측기의 죽음이다.
        .with_startup_timeout(Duration::from_secs(180))
        .with_label("project", "keycloaksdk")
        .start()
        .await
        .expect("keycloak container must start");
    let port = container
        .get_host_port_ipv4(8080.tcp())
        .await
        .expect("mapped 8080 host port");
    (container, format!("http://localhost:{port}"))
}

/// 준비 상태 폴링 — stdout 마커 이후에도 imported realm 라우트가 200을 줄 때까지 대기
/// (too-early connect의 flaky 000/connection-refused 방지). 최대 60초 유한 재시도.
async fn wait_until_realm_ready(base: &str) {
    let http = reqwest::Client::new();
    let url = format!("{base}/realms/it-realm/.well-known/openid-configuration");
    for _ in 0..60 {
        if let Ok(resp) = http.get(&url).send().await
            && resp.status().is_success()
        {
            return;
        }
        tokio::time::sleep(Duration::from_secs(1)).await;
    }
    panic!("keycloak it-realm not ready after 60s: {url}");
}

/// 저수준 생성자에 주는 빌더 — 타임아웃은 호출자의 몫이다.
fn http_builder() -> reqwest::ClientBuilder {
    reqwest::Client::builder().timeout(Duration::from_secs(30))
}

/// `KeycloakClient` 없이 공개 생성자로만 배선한다(`full_flow` 의 0 단계).
async fn low_level_wiring_works(cfg: &KeycloakConfig) {
    let endpoints = OidcEndpoints::new(cfg);
    let jwks =
        JwksStore::with_http_builder(endpoints.jwks(), http_builder(), cfg.jwks_min_refetch_secs)
            .unwrap();
    let validator = JwtValidator::new(cfg, &endpoints, jwks).unwrap();
    let auth =
        AuthClient::with_http_builder(cfg.clone(), endpoints, http_builder(), validator).unwrap();
    let token = auth.client_credentials_token().await.unwrap();
    auth.validate(&token.access_token).await.unwrap();
    let provider =
        ClientCredentialsTokenProvider::with_http_builder(cfg.clone(), http_builder()).unwrap();
    let admin = AdminClient::with_http_builder(cfg, http_builder(), Arc::new(provider)).unwrap();
    let realm = admin.get_realm().await.unwrap();
    assert_eq!(realm.realm.as_deref(), Some(cfg.realm.as_str()));
}

#[tokio::test]
#[ignore = "Docker 필요 — 실제 Keycloak 26.6 기동"]
async fn full_flow() {
    let (_container, base) = start_keycloak().await;
    wait_until_realm_ready(&base).await;

    // 리소스 이름 고유화(런당 유일) — 나노초 접미사.
    let suffix = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_nanos();

    let cfg = KeycloakConfig::new(base.as_str(), "it-realm", "it-client")
        .unwrap()
        .with_client_secret("it-secret");
    let client = KeycloakClient::new(cfg.clone()).unwrap();

    // ── 0) 저수준 배선 — `with_http_builder` 넷만으로 부여 · 검증(JWKS) · admin 조회가 돈다 ──
    low_level_wiring_works(&cfg).await;

    // ── 1) client-credentials ──
    let token = client.auth().client_credentials_token().await.unwrap();
    assert!(
        !token.access_token.is_empty(),
        "access token must be non-empty"
    );

    // ── 2) validate(실 JWKS·RS256 강화) ──
    let vt = client.auth().validate(&token.access_token).await.unwrap();
    assert!(
        vt.audience.contains(&"it-client".to_string()),
        "aud must contain it-client (audience mapper), got {:?}",
        vt.audience
    );
    assert!(
        vt.issuer.ends_with("/realms/it-realm"),
        "issuer must end with /realms/it-realm, got {}",
        vt.issuer
    );

    // ── 3) introspect ──
    let ir = client.auth().introspect(&token.access_token).await.unwrap();
    assert!(ir.active, "introspection must report active=true");

    // ── 4) user CRUD ──
    let uname = format!("rust-it-user-{suffix}");
    client
        .admin()
        .create_user(UserRepresentation {
            username: Some(uname.clone()),
            email: Some(format!("{uname}@example.com")),
            enabled: Some(true),
            ..Default::default()
        })
        .await
        .unwrap();
    // 정확일치 단건 조회 — 잘림이 구조적으로 불가능한 경로다(username은 realm 안에서 유일).
    let uid = client
        .admin()
        .find_user_by_username(&uname)
        .await
        .unwrap()
        .and_then(|u| u.id.clone())
        .expect("created user must be found by exact search");

    // 페이지 경계가 실제로 서버에 전달되는지는 실 Keycloak만 증명할 수 있다 —
    // 단위테스트는 우리가 **무엇을 보내는지**만 잠그고, 여기서는 **서버가 지키는지**를 본다.
    // (이전 구현은 max=20을 하드코딩해 21번째부터 조용히 잘렸고, 그 사실을 알 방법이 없었다.)
    let page = client
        .admin()
        .search_users(Some(&uname), 0, 1)
        .await
        .unwrap();
    assert_eq!(page.len(), 1, "max=1을 보냈으면 서버도 1건만 돌려줘야 한다");
    // 그 1건이 **방금 만든 사용자**여야 한다 — 건수만 보면 username 필터가 빠져도 통과한다(realm 첫 사용자 1건).
    assert_eq!(
        page[0].id.as_deref(),
        Some(uid.as_str()),
        "search_users(username) must return the user we just created, got {:?}",
        page[0].username
    );
    let got = client.admin().get_user(&uid).await.unwrap();
    assert_eq!(got.username.as_deref(), Some(uname.as_str()));

    // 부분(sparse) 갱신 — first_name만 보내고 신원 필드가 보존되는지 본다.
    client
        .admin()
        .update_user(
            &uid,
            UserRepresentation {
                first_name: Some("Ada".into()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    let after = client.admin().get_user(&uid).await.unwrap();
    assert_eq!(after.first_name.as_deref(), Some("Ada"));
    assert_eq!(
        after.username.as_deref(),
        Some(uname.as_str()),
        "sparse update must not clobber username"
    );

    client.admin().delete_user(&uid).await.unwrap();

    // ── 5) delete 후 조회 → NotFound ──
    let err = client.admin().get_user(&uid).await.unwrap_err();
    assert!(
        matches!(err, KeycloakError::Admin(AdminError::NotFound)),
        "deleted user get must map to Admin(NotFound), got {err:?}"
    );

    // ── 6) client CRUD (create → get by uuid → update → get → list → delete → get → NotFound) ──
    let client_id = format!("rust-it-cli-{suffix}");
    let client_uuid = client
        .admin()
        .create_client(ClientRepresentation {
            client_id: Some(client_id.clone()),
            ..Default::default()
        })
        .await
        .unwrap()
        .expect("create_client must return internal uuid via Location header");
    let gc = client.admin().get_client(&client_uuid).await.unwrap();
    assert_eq!(gc.client_id.as_deref(), Some(client_id.as_str()));
    // ⚠️ update 넷은 전부 경로(주소)와 body(새 값)를 분리해 넘긴다 — 합치면 rename이 조용한 no-op이 된다.
    client
        .admin()
        .update_client(
            &client_uuid,
            ClientRepresentation {
                client_id: Some(client_id.clone()),
                description: Some("updated by e2e".into()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(
        client
            .admin()
            .get_client(&client_uuid)
            .await
            .unwrap()
            .description
            .as_deref(),
        Some("updated by e2e")
    );
    assert!(
        client
            .admin()
            .list_clients(0, 200)
            .await
            .unwrap()
            .iter()
            .any(|c| c.id.as_deref() == Some(client_uuid.as_str())),
        "list_clients must include the client we just created"
    );
    client.admin().delete_client(&client_uuid).await.unwrap();
    // ⚠️ `unwrap_err()` 는 Ok 값을 통째로 찍는다 — client 표현에는 `secret` 이 있다. 실패 문구에는 clientId 만 싣는다.
    let client_err = client.admin().get_client(&client_uuid).await;
    assert!(
        matches!(client_err, Err(KeycloakError::Admin(AdminError::NotFound))),
        "deleted client get must map to Admin(NotFound), got {:?}",
        client_err.map(|c| c.client_id)
    );

    // ── 7) role CRUD (realm role by name — create → get → update → get → list → delete → get → NotFound) ──
    let role_name = format!("rust-it-role-{suffix}");
    client
        .admin()
        .create_role(RoleRepresentation {
            name: Some(role_name.clone()),
            ..Default::default()
        })
        .await
        .unwrap();
    let gr = client.admin().get_role(&role_name).await.unwrap();
    assert_eq!(gr.name.as_deref(), Some(role_name.as_str()));
    client
        .admin()
        .update_role(
            &role_name,
            RoleRepresentation {
                name: Some(role_name.clone()),
                description: Some("updated by e2e".into()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(
        client
            .admin()
            .get_role(&role_name)
            .await
            .unwrap()
            .description
            .as_deref(),
        Some("updated by e2e")
    );
    assert!(
        client
            .admin()
            .list_roles(0, 200)
            .await
            .unwrap()
            .iter()
            .any(|r| r.name.as_deref() == Some(role_name.as_str())),
        "list_roles must include the role we just created"
    );
    client.admin().delete_role(&role_name).await.unwrap();
    let role_err = client.admin().get_role(&role_name).await.unwrap_err();
    assert!(
        matches!(role_err, KeycloakError::Admin(AdminError::NotFound)),
        "deleted role get must map to Admin(NotFound), got {role_err:?}"
    );

    // ── 8) group CRUD (create → get by id → list → rename → get → delete → get → NotFound) ──
    let group_name = format!("rust-it-grp-{suffix}");
    let gid = client
        .admin()
        .create_group(GroupRepresentation {
            name: Some(group_name.clone()),
            ..Default::default()
        })
        .await
        .unwrap()
        .expect("create_group must return id via Location header");
    let gg = client.admin().get_group(&gid).await.unwrap();
    assert_eq!(gg.name.as_deref(), Some(group_name.as_str()));
    assert!(
        client
            .admin()
            .list_groups(0, 200)
            .await
            .unwrap()
            .iter()
            .any(|g| g.id.as_deref() == Some(gid.as_str())),
        "list_groups must include the group we just created"
    );
    // rename — 경로는 id, body에 **새** 이름. 둘을 합치는 구현에서는 이 단언이 깨진다.
    let renamed = format!("{group_name}-renamed");
    client
        .admin()
        .update_group(
            &gid,
            GroupRepresentation {
                name: Some(renamed.clone()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(
        client
            .admin()
            .get_group(&gid)
            .await
            .unwrap()
            .name
            .as_deref(),
        Some(renamed.as_str()),
        "rename must take effect — a no-op here means path was built from the body"
    );
    client.admin().delete_group(&gid).await.unwrap();
    let group_err = client.admin().get_group(&gid).await.unwrap_err();
    assert!(
        matches!(group_err, KeycloakError::Admin(AdminError::NotFound)),
        "deleted group get must map to Admin(NotFound), got {group_err:?}"
    );

    // ── 8b) realms list/update — it-client 서비스계정은 픽스처에서 view-realm·manage-realm을 갖는다.
    // (신규 realm **생성**만 master 전용이라 아래 10)에서 403을 확인한다.)
    assert!(
        client
            .admin()
            .list_realms()
            .await
            .unwrap()
            .iter()
            .any(|r| r.realm.as_deref() == Some("it-realm")),
        "list_realms must include the realm this service account lives in"
    );
    client
        .admin()
        .update_realm(
            "it-realm",
            RealmRepresentation {
                realm: Some("it-realm".into()),
                display_name: Some("updated by e2e".into()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(
        client
            .admin()
            .get_realm()
            .await
            .unwrap()
            .display_name
            .as_deref(),
        Some("updated by e2e")
    );

    // ── 8c) 관계 — realm 역할 매핑 · 그룹 멤버십(일곱 메서드). 역할은 이름이 아니라 get_role 이 돌려준 representation
    //    (id · name 이 다 있다)을 넘긴다 — SDK 는 이름을 id 로 풀지 않는다.
    let rel_user = format!("rust-it-rel-user-{suffix}");
    let rel_uid = client
        .admin()
        .create_user(UserRepresentation {
            username: Some(rel_user.clone()),
            enabled: Some(true),
            ..Default::default()
        })
        .await
        .unwrap()
        .expect("create_user must return id via Location header");
    let rel_role = format!("rust-it-rel-role-{suffix}");
    client
        .admin()
        .create_role(RoleRepresentation {
            name: Some(rel_role.clone()),
            ..Default::default()
        })
        .await
        .unwrap();
    let role_rep = client.admin().get_role(&rel_role).await.unwrap();
    let has_role = |roles: &[RoleRepresentation]| {
        roles
            .iter()
            .any(|r| r.name.as_deref() == Some(rel_role.as_str()))
    };
    client
        .admin()
        .add_user_realm_roles(&rel_uid, vec![role_rep.clone()])
        .await
        .unwrap();
    assert!(
        has_role(&client.admin().user_realm_roles(&rel_uid).await.unwrap()),
        "user_realm_roles must list the role just mapped"
    );
    client
        .admin()
        .remove_user_realm_roles(&rel_uid, vec![role_rep])
        .await
        .unwrap();
    assert!(
        !has_role(&client.admin().user_realm_roles(&rel_uid).await.unwrap()),
        "user_realm_roles must not list the role after removal"
    );

    let rel_group = format!("rust-it-rel-grp-{suffix}");
    let rel_gid = client
        .admin()
        .create_group(GroupRepresentation {
            name: Some(rel_group.clone()),
            ..Default::default()
        })
        .await
        .unwrap()
        .expect("create_group must return id via Location header");
    client.admin().join_group(&rel_uid, &rel_gid).await.unwrap();
    let in_user_groups = |groups: &[GroupRepresentation]| {
        groups
            .iter()
            .any(|g| g.id.as_deref() == Some(rel_gid.as_str()))
    };
    let in_members = |users: &[UserRepresentation]| {
        users
            .iter()
            .any(|u| u.id.as_deref() == Some(rel_uid.as_str()))
    };
    assert!(
        in_user_groups(&client.admin().user_groups(&rel_uid, 0, 100).await.unwrap()),
        "user_groups must list the group just joined"
    );
    assert!(
        in_members(
            &client
                .admin()
                .group_members(&rel_gid, 0, 100)
                .await
                .unwrap()
        ),
        "group_members must list the user who just joined"
    );
    client
        .admin()
        .leave_group(&rel_uid, &rel_gid)
        .await
        .unwrap();
    assert!(
        !in_user_groups(&client.admin().user_groups(&rel_uid, 0, 100).await.unwrap()),
        "user_groups must not list the group after leaving"
    );
    assert!(
        !in_members(
            &client
                .admin()
                .group_members(&rel_gid, 0, 100)
                .await
                .unwrap()
        ),
        "group_members must not list the user after leaving"
    );
    client.admin().delete_group(&rel_gid).await.unwrap();
    client.admin().delete_role(&rel_role).await.unwrap();
    client.admin().delete_user(&rel_uid).await.unwrap();

    // ── 9) raw() — 내부 KeycloakAdmin 노출(탈출구, 문서화된 은닉성 예외). 값을 받기만 하면 SDK 토큰 공급자
    //    (`SdkTokenSupplier`)가 한 번도 불리지 않는다 — 실제 호출로 그 배선이 실서버에 토큰을 싣는지 본다.
    let raw_realm = client.admin().raw().realm_get("it-realm").await.unwrap();
    assert_eq!(raw_realm.realm.as_deref(), Some("it-realm"));

    // ── 9b) AuthClient 를 TokenProvider 로 — 소비자가 쓸 수 있는 공개 구현(무캐시 · 매 호출 새 부여). 그 토큰이 실서버에서
    //    활성이다.
    let via_trait = TokenProvider::access_token(client.auth()).await.unwrap();
    assert!(client.auth().introspect(&via_trait).await.unwrap().active);
    // 무캐시 — 둘째 호출은 새 부여다(그래서 admin 에는 캐싱 공급자를 배선한다).
    assert_ne!(
        TokenProvider::access_token(client.auth()).await.unwrap(),
        via_trait
    );

    // ── 10) it-client 서비스계정으로 realm 생성 시도 → 403(master 전용, 문서화된 실서버 동작) ──
    let denied = client
        .admin()
        .create_realm(RealmRepresentation {
            realm: Some(format!("rust-it-denied-{suffix}")),
            enabled: Some(true),
            ..Default::default()
        })
        .await;
    assert!(
        matches!(denied, Err(KeycloakError::Admin(AdminError::Forbidden))),
        "realm create via it-client service account must be 403 Forbidden, got {denied:?}"
    );

    // ── 11) realm CRUD via master-admin (POST /admin/realms는 master 전용) ──
    // 이 테스트가 만들고 지우는 realm 하나로 create → get → list → update → get → delete → get → NotFound 를 돈다
    // (8b 의 list·update 는 픽스처 it-realm 을 만질 뿐이라 이 레코드의 수명을 증명하지 않는다).
    let master_provider: Arc<dyn TokenProvider> = Arc::new(MasterTokenProvider::new(&base));
    let master_cfg = KeycloakConfig::new(base.as_str(), "master", "admin-cli").unwrap();
    let master_admin =
        AdminClient::with_http_builder(&master_cfg, http_builder(), master_provider.clone())
            .unwrap();

    let new_realm = format!("rust-it-realm-{suffix}");
    master_admin
        .create_realm(RealmRepresentation {
            realm: Some(new_realm.clone()),
            enabled: Some(true),
            display_name: Some("created by e2e".into()),
            ..Default::default()
        })
        .await
        .unwrap();

    // 존재 확인 — 새 realm 스코프 AdminClient로 get_realm(master 토큰은 전역 admin이라 어느 realm이든 조회).
    let verify_cfg = KeycloakConfig::new(base.as_str(), new_realm.as_str(), "admin-cli").unwrap();
    let verify_admin =
        AdminClient::with_http_builder(&verify_cfg, http_builder(), master_provider.clone())
            .unwrap();
    let got_realm = verify_admin.get_realm().await.unwrap();
    assert_eq!(
        got_realm.realm.as_deref(),
        Some(new_realm.as_str()),
        "created realm must be retrievable via master admin"
    );
    assert_eq!(got_realm.display_name.as_deref(), Some("created by e2e"));

    // list — master 토큰은 전역 admin 이라 모든 realm 을 본다. 그 안에 방금 만든 realm 이 있어야 한다.
    assert!(
        master_admin
            .list_realms()
            .await
            .unwrap()
            .iter()
            .any(|r| r.realm.as_deref() == Some(new_realm.as_str())),
        "list_realms must include the realm we just created"
    );

    // update → get — 경로는 현재 이름, body 에 새 값. 만든 값("created by e2e")에서 바뀌었는지 본다.
    master_admin
        .update_realm(
            &new_realm,
            RealmRepresentation {
                realm: Some(new_realm.clone()),
                display_name: Some("updated by e2e".into()),
                ..Default::default()
            },
        )
        .await
        .unwrap();
    assert_eq!(
        verify_admin
            .get_realm()
            .await
            .unwrap()
            .display_name
            .as_deref(),
        Some("updated by e2e"),
        "update_realm must take effect on the realm we created"
    );

    master_admin.delete_realm(&new_realm).await.unwrap();

    // realm delete 후 조회 → NotFound(realm CRUD 완주 증명).
    let realm_err = verify_admin.get_realm().await.unwrap_err();
    assert!(
        matches!(realm_err, KeycloakError::Admin(AdminError::NotFound)),
        "deleted realm get must map to Admin(NotFound), got {realm_err:?}"
    );
}

/// master 의 서비스 계정이 `for_realm` 으로 it-realm 의 사용자를 만들고 읽고 지운다. 그 사용자는 master 에 없고, it-realm 에
/// 설정된 클라이언트에는 보인다.
#[tokio::test]
#[ignore = "Docker 필요 — 실제 Keycloak 26.6 기동"]
async fn for_realm_manages_a_second_realm() {
    let (_container, base) = start_keycloak().await;
    wait_until_realm_ready(&base).await;
    let client = |realm: &str, id: &str, secret: &str| {
        let cfg = KeycloakConfig::new(base.as_str(), realm, id)
            .unwrap()
            .with_client_secret(secret);
        KeycloakClient::new(cfg).unwrap()
    };
    let master = client("master", MASTER_CLIENT_ID, MASTER_CLIENT_SECRET);
    let own = client("it-realm", "it-client", "it-secret");
    let view = master.admin().for_realm("it-realm").unwrap();

    let uid = view
        .create_user(UserRepresentation {
            username: Some("rust-it-for-realm".into()),
            enabled: Some(true),
            ..Default::default()
        })
        .await
        .unwrap()
        .expect("user id");
    for admin in [&view, own.admin()] {
        let user = admin.get_user(&uid).await.unwrap();
        assert_eq!(user.username.as_deref(), Some("rust-it-for-realm"));
    }
    let not_found = |r: SdkResult<UserRepresentation>| {
        matches!(r, Err(KeycloakError::Admin(AdminError::NotFound)))
    };
    assert!(not_found(master.admin().get_user(&uid).await));
    view.delete_user(&uid).await.unwrap();
    assert!(not_found(view.get_user(&uid).await));
}

/// 클라이언트 역할 · 시크릿 · 사용자의 자격 증명 · 세션 — 파사드 메서드 열다섯을 실서버 한 흐름으로.
/// 비밀번호 로그인은 이 시험이 만든 클라이언트로 하고 그 시크릿은 재발급한 것이다 — 옛 시크릿은 거부된다.
#[tokio::test]
#[ignore = "Docker 필요 — 실제 Keycloak 26.6 기동"]
async fn client_roles_credentials_and_sessions() {
    let (_container, base) = start_keycloak().await;
    wait_until_realm_ready(&base).await;
    let cfg = KeycloakConfig::new(base.as_str(), "it-realm", "it-client")
        .unwrap()
        .with_client_secret("it-secret");
    let client = KeycloakClient::new(cfg).unwrap();
    let a = client.admin();

    let cid = a
        .create_client(ClientRepresentation {
            client_id: Some("rust-it-crc".into()),
            enabled: Some(true),
            public_client: Some(false),
            direct_access_grants_enabled: Some(true),
            secret: Some("fake-first-secret".into()),
            ..Default::default()
        })
        .await
        .unwrap()
        .expect("client uuid");
    // 이메일 · 이름이 없으면 Keycloak 이 비밀번호 로그인을 「Account is not fully set up」으로 막는다.
    let uid = a
        .create_user(UserRepresentation {
            username: Some("rust-it-crc-user".into()),
            enabled: Some(true),
            email: Some("rust-it-crc@example.com".into()),
            first_name: Some("Ada".into()),
            last_name: Some("Example".into()),
            ..Default::default()
        })
        .await
        .unwrap()
        .expect("user id");

    // ── 역할: 생성(이름에 `/` · 공백) → 중복 409 → 단건 → 목록 → rename ──
    let named = |name: &str| RoleRepresentation {
        name: Some(name.into()),
        ..Default::default()
    };
    a.create_client_role(&cid, named("a/b role")).await.unwrap();
    assert!(matches!(
        a.create_client_role(&cid, named("a/b role")).await,
        Err(KeycloakError::Admin(AdminError::Conflict))
    ));
    let created = a.get_client_role(&cid, "a/b role").await.unwrap();
    let listed = a.client_roles(&cid, 0, 100).await.unwrap();
    assert!(listed.iter().any(|r| r.id == created.id));
    a.update_client_role(&cid, "a/b role", named("renamed"))
        .await
        .unwrap();
    let role = a.get_client_role(&cid, "renamed").await.unwrap();
    assert_eq!(role.id, created.id, "rename 은 같은 역할이다");
    assert!(matches!(
        a.get_client_role(&cid, "a/b role").await,
        Err(KeycloakError::Admin(AdminError::NotFound))
    ));

    // ── 매핑: 추가 → 목록 → 빈 목록 제거는 아무것도 지우지 않는다 → 제거 ──
    a.add_user_client_roles(&uid, &cid, vec![role.clone()])
        .await
        .unwrap();
    a.remove_user_client_roles(&uid, &cid, vec![])
        .await
        .unwrap();
    a.remove_user_realm_roles(&uid, vec![]).await.unwrap();
    let mapped = a.user_client_roles(&uid, &cid).await.unwrap();
    assert_eq!(mapped.len(), 1, "빈 목록은 매핑을 지우지 않는다");
    assert_eq!(mapped[0].id, role.id);
    assert!(
        !a.user_realm_roles(&uid).await.unwrap().is_empty(),
        "빈 목록은 realm 매핑(기본 역할)도 지우지 않는다"
    );
    a.remove_user_client_roles(&uid, &cid, vec![role])
        .await
        .unwrap();
    assert!(a.user_client_roles(&uid, &cid).await.unwrap().is_empty());
    a.delete_client_role(&cid, "renamed").await.unwrap();
    assert!(a.client_roles(&cid, 0, 100).await.unwrap().is_empty());

    // ── 시크릿: 조회 → 재발급 → 다르다 ──
    let first = a.get_client_secret(&cid).await.unwrap().value;
    assert_eq!(first.as_deref(), Some("fake-first-secret"));
    let second = a.regenerate_client_secret(&cid).await.unwrap().value;
    assert!(second.is_some() && second != first);
    assert_eq!(a.get_client_secret(&cid).await.unwrap().value, second);

    // ── 비밀번호 → 자격 증명 → 로그인 → 세션 → 로그아웃 → 자격 증명 삭제 ──
    a.reset_user_password(&uid, "fake-it-password", false)
        .await
        .unwrap();
    let credentials = a.user_credentials(&uid).await.unwrap();
    assert_eq!(credentials.len(), 1);
    assert_eq!(credentials[0].type_.as_deref(), Some("password"));

    let http = reqwest::Client::new();
    let login = async |secret: &str| {
        http.post(format!(
            "{base}/realms/it-realm/protocol/openid-connect/token"
        ))
        .form(&[
            ("grant_type", "password"),
            ("client_id", "rust-it-crc"),
            ("client_secret", secret),
            ("username", "rust-it-crc-user"),
            ("password", "fake-it-password"),
        ])
        .send()
        .await
        .unwrap()
        .status()
        .as_u16()
    };
    assert_eq!(
        login("fake-first-secret").await,
        401,
        "옛 시크릿은 곧바로 무효다"
    );
    assert_eq!(login(second.as_deref().unwrap()).await, 200);

    let sessions = a.user_sessions(&uid).await.unwrap();
    assert_eq!(sessions.len(), 1);
    assert_eq!(sessions[0].user_id.as_deref(), Some(uid.as_str()));
    a.logout_user(&uid).await.unwrap();
    assert!(a.user_sessions(&uid).await.unwrap().is_empty());

    let credential_id = credentials[0].id.as_deref().expect("credential id");
    a.delete_user_credential(&uid, credential_id).await.unwrap();
    assert!(a.user_credentials(&uid).await.unwrap().is_empty());

    a.delete_user(&uid).await.unwrap();
    a.delete_client(&cid).await.unwrap();
}

// ══ 인가 코드 교환 E2E ══════════════════════════════════════════════════════════════════════
//
// `exchange_code*` 의 nonce 대조와 id_token 서명 검증은 지금까지 wiremock 토큰으로만 돌았다. 여기서는
// `browser_login` 으로 실제 로그인해 받은 코드를 교환하고, **서버가 서명한** 토큰에 대고 거부 경로까지
// 돈다. 모양은 python `tests/integration/test_code_exchange_it.py` 와 같다. 서명만 틀린 RS256 은
// 실서버가 못 만든다 — `tests/forged_id_token.rs`(단위) 가 맡는다.
//
// ⚠️ 컨테이너 하나를 시나리오 전부가 쓴다. `#[tokio::test]` 마다 런타임이 따로라 테스트 사이에서
// 컨테이너를 나눌 수 없고(정적 보관은 Drop 이 안 돌아 컨테이너가 샌다), 시나리오마다 띄우면 KC 가
// 스무 번 뜬다. 그래서 시나리오를 `tokio::spawn` 으로 하나씩 돌려 panic 을 잡고 **이름을 모아**
// 실패시킨다 — 하나가 빨개도 나머지가 돌고, 실패 목록이 곧 「어느 시나리오가 잡았나」다.

const REDIRECT_URI: &str = "http://localhost/it-callback";
const ALICE: (&str, &str) = ("alice", "alice-password");
/// realm JSON 의 `it-web` — 표준 흐름 · PKCE S256 강제 · RS256.
/// ⚠️ audience 매퍼는 introspect 용이다 — `aud` 가 없는 접근 토큰을 Keycloak 26.6 은 발급한 그
/// 클라이언트가 물어도 `{"active": false}` 로 답한다(python 파일럿 실측).
const IT_WEB: (&str, &str) = ("it-web", "it-web-secret");
/// realm JSON 의 `it-web-hs256` — id_token 을 realm 의 HMAC 키로 서명한다(대칭키는 JWKS 에 없다).
const IT_WEB_HS256: (&str, &str) = ("it-web-hs256", "it-web-hs256-secret");
const RS256_ONLY: &[&str] = &["RS256"];
const UNEXPECTED_NONCE: &str = "authorization code exchange failed: unexpected nonce";
/// ⚠️ rust 는 kid 를 핀보다 **먼저** 푼다(`JwtValidator::validate` 의 (2) → (3)). HMAC 키의 kid 는 JWKS 에
/// 없으므로 핀이 RS256 뿐이면 여기서 거부된다 — python 은 핀이 먼저 거부한다.
const KID_OUTSIDE_JWKS: &str =
    "authorization code exchange failed: invalid id_token: token validation error: unknown kid";
const MISSING_ID_TOKEN: &str =
    "authorization code exchange failed: missing id_token for nonce validation";
const ID_TOKEN_AUDIENCE_MISMATCH: &str = "authorization code exchange failed: invalid id_token: \
     token validation error: token verification failed: audience mismatch";
/// access 검증(`validate()`)의 거부 — 교환 접두가 없다.
const ACCESS_AUDIENCE_MISMATCH: &str = "token verification failed: audience mismatch";
/// realm JSON 의 `it-web-foreign-aud` — 하드코딩 클레임 매퍼가 id_token `aud` 를 `it-client` 로 **덮어쓴다**
/// (client id 가 빠진다). 실서버가 client id 없는 id_token 을 서명하는 유일한 길이다.
const IT_WEB_FOREIGN_AUD: (&str, &str) = ("it-web-foreign-aud", "it-web-foreign-aud-secret");
const ALGORITHM_NOT_PINNED: &str = "authorization code exchange failed: invalid id_token: \
     token validation error: token verification failed: algorithm not allowed";
/// 서명이 깨진 refresh token 으로 로그아웃할 때 — Keycloak 26.6 의 상태코드는 실측으로 고정한다.
const LOGOUT_REFUSED: &str = "authentication error: logout failed (HTTP 400)";
/// access 검증(`validate()`)이 실서버 id_token 을 거부하는 문구 — Keycloak 은 id_token 의 `typ` 를 `ID` 로 싣는다.
const NOT_AN_ACCESS_TOKEN_ID: &str = "not an access token (typ ID)";
/// id_token 검사(`validate_id_token`)가 typ 가 `"ID"` 가 아닌 토큰을 거부하는 문구 — 교환 접두가 없다.
const NOT_AN_ID_TOKEN: &str = "not an id_token (typ is not \"ID\")";

/// JWT 페이로드를 **아무것도 검증하지 않고** 읽는다 — 서버가 무엇을 실었는지 보는 전제 확인 전용이다. 검증한 id_token
/// 클레임은 `validate_id_token` 으로 읽는다. ⚠️ `validate()` 로 읽지 말 것 — access 검증이라 id_token(typ `ID`)을 거부한다.
fn unverified_claims(jwt: &str) -> serde_json::Value {
    let payload = jwt.split('.').nth(1).expect("a JWS payload");
    let raw =
        base64::Engine::decode(&base64::engine::general_purpose::URL_SAFE_NO_PAD, payload).unwrap();
    serde_json::from_slice(&raw).unwrap()
}

/// 페이로드의 `aud` — 하나면 문자열, 여럿이면 배열이다.
fn audience_of(claims: &serde_json::Value) -> Vec<String> {
    match &claims["aud"] {
        serde_json::Value::String(s) => vec![s.clone()],
        serde_json::Value::Array(a) => a
            .iter()
            .filter_map(|v| v.as_str().map(String::from))
            .collect(),
        _ => vec![],
    }
}

/// rust 의 인가 요청·교환은 두 짝이다 — config 의 redirect_uri 를 쓰는 짝과 호출마다 받는 짝.
#[derive(Clone, Copy, Debug)]
enum Redirect {
    /// `with_redirect_uri` + `create_authorization_request` + `exchange_code`.
    Config,
    /// config 에 redirect_uri 가 **없다** + `*_with_redirect` 둘. config 값이 없으면 상류가 issuer URL
    /// 을 기본값으로 쓰는데 그것은 등록된 콜백이 아니다 — 두 메서드가 인자를 안 실으면 로그인 페이지가
    /// 안 뜨거나(인가) `invalid_grant`(교환)로 빨개진다.
    PerCall,
}

struct Env {
    base: String,
    alice_id: String,
}

fn web_config(
    base: &str,
    (client_id, secret): (&str, &str),
    algorithms: &[&str],
    redirect: Redirect,
) -> KeycloakConfig {
    let cfg = KeycloakConfig::new(base, "it-realm", client_id)
        .unwrap()
        .with_client_secret(secret)
        .with_signature_algorithms(algorithms.iter().map(|a| a.to_string()).collect());
    match redirect {
        Redirect::Config => cfg.with_redirect_uri(REDIRECT_URI),
        Redirect::PerCall => cfg,
    }
}

fn web_client(
    base: &str,
    client: (&str, &str),
    algorithms: &[&str],
    redirect: Redirect,
) -> KeycloakClient {
    KeycloakClient::new(web_config(base, client, algorithms, redirect)).unwrap()
}

fn authorization_request(kc: &KeycloakClient, redirect: Redirect) -> AuthorizationRequest {
    match redirect {
        Redirect::Config => kc.auth().create_authorization_request(),
        Redirect::PerCall => kc
            .auth()
            .create_authorization_request_with_redirect(REDIRECT_URI)
            .unwrap(),
    }
}

async fn exchange(
    kc: &KeycloakClient,
    redirect: Redirect,
    code: &str,
    request: &AuthorizationRequest,
    nonce: Option<&str>,
) -> SdkResult<TokenSet> {
    let verifier = request.code_verifier.as_str();
    match redirect {
        Redirect::Config => kc.auth().exchange_code(code, verifier, nonce).await,
        Redirect::PerCall => {
            kc.auth()
                .exchange_code_with_redirect(code, verifier, REDIRECT_URI, nonce)
                .await
        }
    }
}

async fn login(kc: &KeycloakClient, redirect: Redirect) -> (AuthorizationRequest, String) {
    let request = authorization_request(kc, redirect);
    let code = browser_login(&request, REDIRECT_URI, ALICE.0, ALICE.1).await;
    (request, code)
}

/// 인가 URL 의 쿼리 한 자리를 고친다 — `edit` 가 `None` 을 주면 그 자리를 뺀다. 그 자리가 원래
/// 있었는지 먼저 본다(없던 것을 「뺐다」고 믿으면 아래 전제가 공허해진다).
fn rewrite_query(
    request: AuthorizationRequest,
    key: &str,
    edit: impl Fn(&str) -> Option<String>,
) -> AuthorizationRequest {
    let mut url = url::Url::parse(&request.url).unwrap();
    let pairs: Vec<(String, String)> = url
        .query_pairs()
        .map(|(k, v)| (k.into_owned(), v.into_owned()))
        .collect();
    assert!(
        pairs.iter().any(|(k, _)| k == key),
        "the SDK must put `{key}` on the authorization URL: {}",
        request.url
    );
    url.query_pairs_mut()
        .clear()
        .extend_pairs(pairs.into_iter().filter_map(|(k, v)| {
            if k == key {
                edit(&v).map(|v| (k, v))
            } else {
                Some((k, v))
            }
        }));
    AuthorizationRequest {
        url: url.to_string(),
        ..request
    }
}

/// 인가 URL 에서 `nonce` 만 뺀다 — 서버가 nonce 클레임 **없는** id_token 을 서명하게 한다.
fn strip_nonce(request: AuthorizationRequest) -> AuthorizationRequest {
    rewrite_query(request, "nonce", |_| None)
}

/// scope 에서 `openid` 를 뺀다 — OIDC 가 아닌 OAuth2 요청이 되어 서버가 id_token 을 **안 준다**.
fn strip_openid_scope(request: AuthorizationRequest) -> AuthorizationRequest {
    rewrite_query(request, "scope", |scope| {
        let kept: Vec<&str> = scope.split(' ').filter(|s| *s != "openid").collect();
        Some(if kept.is_empty() {
            "profile".to_string()
        } else {
            kept.join(" ")
        })
    })
}

/// 로거가 찍을 모든 모양 — Display · Debug · 예쁜 Debug · `source()` 사슬 — 에 비밀이 없다.
/// SDK 스스로는 로그도 stdout 도 쓰지 않는다(`rust/src` 에 log·tracing·print 가 없다) — 소비자가
/// 오류를 찍는 이 경로가 전부다. 원문과 앞 10자(접두 노출)를 본다.
fn assert_secrets_absent(err: &KeycloakError, hidden: &[(&str, &str)]) {
    let mut printed = format!("{err}\n{err:?}\n{err:#?}");
    let mut cause = std::error::Error::source(err);
    while let Some(link) = cause {
        printed.push_str(&format!("\n{link}\n{link:?}"));
        cause = link.source();
    }
    for (name, secret) in hidden {
        assert!(secret.len() >= 10, "{name} is too short to be a canary");
        // ⚠️ 실패 문구에 비밀을 싣지 않는다 — 이름만.
        assert!(!printed.contains(secret), "{name} leaked into the error");
        assert!(
            !printed.contains(&secret[..10]),
            "a prefix of {name} leaked into the error"
        );
    }
}

/// SDK 가 거부한 교환 — 서버 OAuth 오류가 아니라(`oauth_error: None`) 정확히 이 문구의 `Auth` 다.
fn assert_refused(result: SdkResult<TokenSet>, expected: &str) {
    match result {
        Err(KeycloakError::Auth {
            message,
            oauth_error,
        }) => {
            assert_eq!(message, expected);
            assert_eq!(oauth_error, None, "the SDK refused, not the server");
        }
        other => panic!("expected Auth({expected:?}), got {other:?}"),
    }
}

/// 서버가 거부한 호출 — `invalid_grant` 코드를 실은 `Auth` 다.
fn assert_invalid_grant<T: std::fmt::Debug>(result: &SdkResult<T>, what: &str) {
    match result {
        Err(KeycloakError::Auth { oauth_error, .. }) => {
            assert_eq!(oauth_error.as_deref(), Some("invalid_grant"), "{what}")
        }
        other => panic!("{what}: expected Auth(invalid_grant), got {other:?}"),
    }
}

async fn exchange_binds_tokens_to_the_nonce_and_user(env: Arc<Env>, redirect: Redirect) {
    let kc = web_client(&env.base, IT_WEB, RS256_ONLY, redirect);
    let hint = "김 철수+a@ex.com";
    let request = kc
        .auth()
        .create_authorization_request_with_params(
            match redirect {
                Redirect::Config => None,
                Redirect::PerCall => Some(REDIRECT_URI),
            },
            &[("login_hint", hint)],
        )
        .unwrap();
    assert_eq!(prefilled_username(&request).await, hint);
    let code = browser_login(&request, REDIRECT_URI, ALICE.0, ALICE.1).await;
    let tokens = exchange(&kc, redirect, &code, &request, Some(&request.nonce))
        .await
        .expect("the exchange must succeed with the nonce the SDK issued");
    assert!(!tokens.access_token.is_empty());
    let refresh_token = tokens.refresh_token.clone().expect("a refresh token");
    let id_token = tokens.id_token.clone().expect("an id_token");
    // access 검증은 실서버 id_token 을 거부한다 — Keycloak 은 id_token 의 typ 를 `ID` 로 싣는다.
    match kc.auth().validate(&id_token).await {
        Err(KeycloakError::TokenValidation(m)) => assert_eq!(m, NOT_AN_ACCESS_TOKEN_ID),
        other => panic!("validate() must refuse the server-signed id_token, got {other:?}"),
    }
    // 클레임은 교환이 쓴 그 검사(공개 `validate_id_token` — 서명 · iss · aud · exp · typ · azp)로 검증해 읽는다.
    let id = kc
        .auth()
        .validate_id_token(&id_token)
        .await
        .expect("the server's id_token passes the public id_token check");
    assert_eq!(
        id.claims.get("nonce").and_then(|v| v.as_str()),
        Some(request.nonce.as_str())
    );
    // sub 는 **독립 원천**(admin API 로 읽은 alice 의 id)과 대조한다.
    assert_eq!(id.subject, env.alice_id);
    // 공개 id_token 검사는 서버의 access 토큰을 거부한다 — aud 가 이 클라이언트를 담으면 typ(`Bearer`)로(나머지는 다
    // 맞는다 — azp 도 이 클라이언트다), 아니면 aud 검사로.
    let access_names_the_client =
        audience_of(&unverified_claims(&tokens.access_token)).contains(&IT_WEB.0.to_string());
    match kc.auth().validate_id_token(&tokens.access_token).await {
        Err(KeycloakError::TokenValidation(m)) if access_names_the_client => {
            assert_eq!(m, NOT_AN_ID_TOKEN)
        }
        Err(KeycloakError::TokenValidation(m)) => assert_eq!(m, ACCESS_AUDIENCE_MISMATCH),
        other => panic!("validate_id_token must refuse the server's access token, got {other:?}"),
    }

    // refresh: 새 접근 토큰을 준다 — 같은 사용자의 활성 토큰이다.
    let refreshed = kc.auth().refresh(&refresh_token).await.expect("refresh");
    assert!(!refreshed.access_token.is_empty());
    assert_ne!(refreshed.access_token, tokens.access_token);
    let refreshed_rt = refreshed
        .refresh_token
        .clone()
        .expect("refresh returns a refresh token");
    let active = kc.auth().introspect(&refreshed.access_token).await.unwrap();
    assert!(active.active, "the refreshed access token must be active");
    assert_eq!(active.username.as_deref(), Some(ALICE.0));

    // logout: 세션을 끝낸다 — 그 refresh token 은 더는 갱신되지 않고 접근 토큰은 비활성이 된다.
    kc.auth().logout(&refreshed_rt).await.expect("logout");
    let hidden = [
        ("refresh_token", refresh_token.as_str()),
        ("refreshed refresh_token", refreshed_rt.as_str()),
        ("client_secret", IT_WEB.1),
    ];
    let ended = kc.auth().refresh(&refreshed_rt).await;
    assert_invalid_grant(&ended, "refresh after logout");
    assert_secrets_absent(&ended.unwrap_err(), &hidden);
    let after = kc.auth().introspect(&refreshed.access_token).await.unwrap();
    assert!(
        !after.active,
        "the access token must be inactive after logout"
    );
    // 서버가 거부한 로그아웃은 성공으로 삼켜지면 안 된다. ⚠️ 끝난 세션을 **같은** refresh token 으로
    // 또 끝내는 것은 거부가 아니다 — Keycloak 26.6 은 204 로 받는다(실측). 서명이 깨진 토큰을 쓴다.
    let tampered = tamper_signature(&refreshed_rt);
    match kc.auth().logout(&tampered).await {
        Err(err @ KeycloakError::Auth { .. }) => {
            assert_eq!(err.to_string(), LOGOUT_REFUSED);
            assert_secrets_absent(&err, &hidden);
            assert_secrets_absent(&err, &[("tampered refresh_token", tampered.as_str())]);
        }
        other => panic!("a logout the server refuses must be an error, got {other:?}"),
    }
}

/// JWT 서명 부분의 **첫** 글자를 바꾼다 — 마지막 글자는 패딩 비트만 바뀌어 같은 바이트로 풀릴 수 있다.
fn tamper_signature(jwt: &str) -> String {
    let at = jwt.rfind('.').expect("a JWT") + 1;
    let swapped = if jwt.as_bytes()[at] == b'A' { "B" } else { "A" };
    format!("{}{swapped}{}", &jwt[..at], &jwt[at + 1..])
}

async fn exchange_refuses_a_nonce_the_server_did_not_sign(env: Arc<Env>, redirect: Redirect) {
    let kc = web_client(&env.base, IT_WEB, RS256_ONLY, redirect);
    let (request, code) = login(&kc, redirect).await;
    let wrong = format!("x{}", request.nonce);
    assert_refused(
        exchange(&kc, redirect, &code, &request, Some(&wrong)).await,
        UNEXPECTED_NONCE,
    );
}

/// nonce 를 빼고 인가받은 코드 — 서버는 nonce 없는 id_token 을 낸다. 부재도 거부다.
async fn exchange_refuses_an_id_token_that_carries_no_nonce(env: Arc<Env>, redirect: Redirect) {
    let kc = web_client(&env.base, IT_WEB, RS256_ONLY, redirect);
    let request = strip_nonce(authorization_request(&kc, redirect));
    // 전제: 서버가 정말 nonce 없이 서명한다(아니면 아래는 부재가 아니라 불일치를 잰다).
    let code = browser_login(&request, REDIRECT_URI, ALICE.0, ALICE.1).await;
    let unchecked = exchange(&kc, redirect, &code, &request, None)
        .await
        .expect("without an expected nonce the exchange succeeds");
    let id_token = unchecked.id_token.expect("an id_token");
    let claims = unverified_claims(&id_token);
    assert!(
        claims.get("nonce").is_none(),
        "precondition: the server signed an id_token without a nonce claim"
    );

    let code = browser_login(&request, REDIRECT_URI, ALICE.0, ALICE.1).await;
    assert_refused(
        exchange(&kc, redirect, &code, &request, Some(&request.nonce)).await,
        UNEXPECTED_NONCE,
    );
}

async fn reused_code_is_refused_without_leaking_it(env: Arc<Env>, redirect: Redirect) {
    let kc = web_client(&env.base, IT_WEB, RS256_ONLY, redirect);
    let (request, code) = login(&kc, redirect).await;
    let tokens = exchange(&kc, redirect, &code, &request, Some(&request.nonce))
        .await
        .expect("the first exchange succeeds");
    let reused = exchange(&kc, redirect, &code, &request, Some(&request.nonce)).await;
    assert_invalid_grant(&reused, "a used code");
    assert_secrets_absent(
        &reused.unwrap_err(),
        &[
            ("code", code.as_str()),
            ("code_verifier", request.code_verifier.as_str()),
            ("client_secret", IT_WEB.1),
            ("access_token", tokens.access_token.as_str()),
            ("refresh_token", tokens.refresh_token.as_deref().unwrap()),
            ("id_token", tokens.id_token.as_deref().unwrap()),
        ],
    );
}

/// `openid` 없이 인가받은 코드 — 서버는 id_token 을 주지 않는다. nonce 를 기대했으면 부재도 거부다.
async fn exchange_refuses_a_response_that_carries_no_id_token(env: Arc<Env>, redirect: Redirect) {
    let kc = web_client(&env.base, IT_WEB, RS256_ONLY, redirect);
    let request = strip_openid_scope(authorization_request(&kc, redirect));
    // 전제: 서버가 정말 id_token 없이 답한다(아니면 아래는 부재가 아니라 다른 것을 잰다).
    let code = browser_login(&request, REDIRECT_URI, ALICE.0, ALICE.1).await;
    let unchecked = exchange(&kc, redirect, &code, &request, None)
        .await
        .expect("without an expected nonce the exchange succeeds");
    assert!(
        unchecked.id_token.is_none(),
        "precondition: no id_token without the openid scope"
    );

    let code = browser_login(&request, REDIRECT_URI, ALICE.0, ALICE.1).await;
    assert_refused(
        exchange(&kc, redirect, &code, &request, Some(&request.nonce)).await,
        MISSING_ID_TOKEN,
    );
}

/// `expected_audience` 재정의(리소스 서버)는 **access 토큰**에만 걸린다 — nonce 교환의 id_token 은
/// client id 로 본다(OIDC Core §2 · §3.1.3.7). 실서버 id_token 의 `aud` 는 client id(`it-web`)라
/// 재정의 값(`it-client`)을 담지 않는다 — 예전에는 그래서 이 교환이 `audience mismatch` 로 거부됐다.
async fn exchange_with_the_nonce_succeeds_under_an_expected_audience_override(
    env: Arc<Env>,
    redirect: Redirect,
) {
    let cfg =
        web_config(&env.base, IT_WEB, RS256_ONLY, redirect).with_expected_audience("it-client");
    let kc = KeycloakClient::new(cfg).unwrap();
    let (request, code) = login(&kc, redirect).await;
    let tokens = exchange(&kc, redirect, &code, &request, Some(&request.nonce))
        .await
        .expect("the id_token carries the client id — the override must not refuse it");

    // 전제: id_token 의 aud 는 client id 이고 재정의 값이 **아니다** — 아니면 위 통과가 아무것도 안 잰다.
    // (서명 · aud 는 위 교환이 이미 검증했다 — 여기서는 서버가 실은 값을 본다.)
    let aud = audience_of(&unverified_claims(
        tokens.id_token.as_deref().expect("an id_token"),
    ));
    assert!(aud.iter().any(|a| a == IT_WEB.0), "precondition: {aud:?}");
    assert!(
        !aud.iter().any(|a| a == "it-client"),
        "precondition: {aud:?}"
    );
    // 같은 클라이언트의 공개 id_token 검사도 같다 — 재정의는 id_token 에 걸리지 않는다.
    kc.auth()
        .validate_id_token(tokens.id_token.as_deref().expect("an id_token"))
        .await
        .expect("validate_id_token under expected_audience=it-client");

    // access 검증은 재정의를 그대로 쓴다 — 담지 않은 토큰은 거부하고, 담은 토큰은 통과한다.
    match kc.auth().validate(&tokens.access_token).await {
        Err(KeycloakError::TokenValidation(m)) => assert_eq!(m, ACCESS_AUDIENCE_MISMATCH),
        other => panic!("validate() must still look for the override, got {other:?}"),
    }
    let service = KeycloakConfig::new(env.base.as_str(), "it-realm", "it-client")
        .unwrap()
        .with_client_secret("it-secret");
    let carries_override = KeycloakClient::new(service)
        .unwrap()
        .auth()
        .client_credentials_token()
        .await
        .expect("it-client's service account")
        .access_token;
    let access = kc
        .auth()
        .validate(&carries_override)
        .await
        .expect("a token audienced at the override validates");
    assert!(access.audience.iter().any(|a| a == "it-client"));
}

/// 서명·kid 는 맞는 **실서버** id_token 이 aud 검사에서 떨어지는 길 — `aud` 를 재정의 값으로 **덮어쓴**
/// id_token(realm 의 하드코딩 클레임 매퍼). aud 가 재정의 값과 같아도 client id 가 없으면 거부다.
/// (위조 RS256 은 서명에서, HS256 은 kid(허용하면 그 앞의 HS 거부)에서 멈춘다. 이것이 서명 **뒤**의 aud 검사에 닿는다.)
async fn id_token_without_the_client_id_is_refused_even_when_it_carries_the_override(
    env: Arc<Env>,
    redirect: Redirect,
) {
    let cfg = web_config(&env.base, IT_WEB_FOREIGN_AUD, RS256_ONLY, redirect)
        .with_expected_audience("it-client");
    let kc = KeycloakClient::new(cfg).unwrap();
    // 전제: 서버가 정말 client id 없이, 재정의 값만 담아 서명했다.
    let (request, code) = login(&kc, redirect).await;
    let unchecked = exchange(&kc, redirect, &code, &request, None)
        .await
        .expect("without an expected nonce the id_token is not validated");
    let id_token = unchecked.id_token.expect("an id_token");
    let payload = id_token.split('.').nth(1).expect("a JWS payload");
    let raw = String::from_utf8(
        base64::Engine::decode(&base64::engine::general_purpose::URL_SAFE_NO_PAD, payload).unwrap(),
    )
    .unwrap();
    // ⚠️ 원문에서 `aud` 가 **한 번**인지 본다 — serde_json 은 중복 키를 조용히 마지막 값으로 덮으므로,
    // 매퍼가 덮어쓴 것이 아니라 키를 하나 더 붙인 것이어도 아래 비교는 통과한다.
    assert_eq!(raw.matches("\"aud\"").count(), 1, "precondition: {raw}");
    let payload: serde_json::Value = serde_json::from_str(&raw).unwrap();
    assert_eq!(payload["aud"], "it-client", "precondition: {payload}");

    let (request, code) = login(&kc, redirect).await;
    assert_refused(
        exchange(&kc, redirect, &code, &request, Some(&request.nonce)).await,
        ID_TOKEN_AUDIENCE_MISMATCH,
    );
}

/// RS256 로 서명된 실서버 id_token 을 핀 밖(`ES256` 만 허용)에 두면 거부된다 — kid 는 JWKS 에 **있다.**
/// HS256 시나리오는 kid 해석(허용하면 그 앞의 HS 거부)에서 먼저 멈춰 핀을 관찰하지 못한다. 이것이 핀을 관찰하는 자리다.
async fn id_token_signed_outside_the_algorithm_pin_is_refused(env: Arc<Env>, redirect: Redirect) {
    let kc = web_client(&env.base, IT_WEB, &["ES256"], redirect);
    let (request, code) = login(&kc, redirect).await;
    let unchecked = exchange(&kc, redirect, &code, &request, None)
        .await
        .expect("without an expected nonce the id_token is not validated");
    let header = jsonwebtoken::decode_header(unchecked.id_token.as_deref().expect("an id_token"))
        .expect("a JWT header");
    assert_eq!(header.alg, jsonwebtoken::Algorithm::RS256, "precondition");
    let kid = header.kid.expect("precondition: a kid");
    assert!(
        realm_jwks_kids(&env.base).await.contains(&kid),
        "precondition: the signing key IS in the JWKS, so only the pin can refuse"
    );

    let (request, code) = login(&kc, redirect).await;
    assert_refused(
        exchange(&kc, redirect, &code, &request, Some(&request.nonce)).await,
        ALGORITHM_NOT_PINNED,
    );
}

async fn realm_jwks_kids(base: &str) -> Vec<String> {
    let url = format!("{base}/realms/it-realm/protocol/openid-connect/certs");
    let jwks: serde_json::Value = reqwest::get(&url).await.unwrap().json().await.unwrap();
    jwks["keys"]
        .as_array()
        .expect("a JWKS")
        .iter()
        .filter_map(|k| k["kid"].as_str().map(str::to_string))
        .collect()
}

/// `it-web-hs256` 의 id_token 은 realm 의 HMAC 키로 서명된다 — 대칭키는 JWKS 에 없다.
async fn id_token_signed_by_a_key_outside_the_jwks_is_refused(
    env: Arc<Env>,
    redirect: Redirect,
    algorithms: &'static [&'static str],
    refused_with: &'static str,
) {
    let kc = web_client(&env.base, IT_WEB_HS256, algorithms, redirect);
    // 전제: 서버가 정말 HS256 으로 서명했고, 그 kid 는 realm JWKS 에 없다. `None` 이면 교환은
    // id_token 을 검증하지 않는다(문서화된 계약) — 그래서 머리글을 볼 수 있다.
    let (request, code) = login(&kc, redirect).await;
    let unchecked = exchange(&kc, redirect, &code, &request, None)
        .await
        .expect("without an expected nonce the id_token is not validated");
    let header = jsonwebtoken::decode_header(unchecked.id_token.as_deref().expect("an id_token"))
        .expect("a JWT header");
    assert_eq!(header.alg, jsonwebtoken::Algorithm::HS256, "precondition");
    let kid = header
        .kid
        .expect("precondition: Keycloak names the HMAC key");
    assert!(
        !realm_jwks_kids(&env.base).await.contains(&kid),
        "precondition: the HMAC key is not published in the JWKS"
    );

    let (request, code) = login(&kc, redirect).await;
    assert_refused(
        exchange(&kc, redirect, &code, &request, Some(&request.nonce)).await,
        refused_with,
    );
}

/// `alice` 의 사용자 id — 토큰의 `sub` 와 대조할 **독립 원천**(admin API)에서 읽는다.
async fn alice_id(base: &str) -> String {
    let cfg = KeycloakConfig::new(base, "it-realm", "it-client")
        .unwrap()
        .with_client_secret("it-secret");
    KeycloakClient::new(cfg)
        .unwrap()
        .admin()
        .find_user_by_username(ALICE.0)
        .await
        .unwrap()
        .and_then(|u| u.id)
        .expect("alice exists in the imported realm")
}

fn panic_text(join: tokio::task::JoinError) -> String {
    match join.try_into_panic() {
        Ok(payload) => payload
            .downcast_ref::<String>()
            .cloned()
            .or_else(|| payload.downcast_ref::<&str>().map(|s| s.to_string()))
            .unwrap_or_else(|| "non-string panic payload".into()),
        Err(join) => join.to_string(),
    }
}

type Scenario = Pin<Box<dyn Future<Output = ()> + Send>>;

#[tokio::test]
#[ignore = "Docker 필요 — 실제 Keycloak 26.6 기동"]
async fn code_exchange() {
    let (_container, base) = start_keycloak().await;
    wait_until_realm_ready(&base).await;
    let env = Arc::new(Env {
        alice_id: alice_id(&base).await,
        base,
    });

    let mut scenarios: Vec<(String, Scenario)> = Vec::new();
    for redirect in [Redirect::Config, Redirect::PerCall] {
        let mut add = |name: &str, scenario: Scenario| {
            scenarios.push((format!("{name}[{redirect:?}]"), scenario));
        };
        add(
            "exchange_binds_tokens_to_the_nonce_and_user",
            Box::pin(exchange_binds_tokens_to_the_nonce_and_user(
                env.clone(),
                redirect,
            )),
        );
        add(
            "exchange_refuses_a_nonce_the_server_did_not_sign",
            Box::pin(exchange_refuses_a_nonce_the_server_did_not_sign(
                env.clone(),
                redirect,
            )),
        );
        add(
            "exchange_refuses_an_id_token_that_carries_no_nonce",
            Box::pin(exchange_refuses_an_id_token_that_carries_no_nonce(
                env.clone(),
                redirect,
            )),
        );
        add(
            "reused_code_is_refused_without_leaking_it",
            Box::pin(reused_code_is_refused_without_leaking_it(
                env.clone(),
                redirect,
            )),
        );
        add(
            "exchange_refuses_a_response_that_carries_no_id_token",
            Box::pin(exchange_refuses_a_response_that_carries_no_id_token(
                env.clone(),
                redirect,
            )),
        );
        add(
            "exchange_with_the_nonce_succeeds_under_an_expected_audience_override",
            Box::pin(
                exchange_with_the_nonce_succeeds_under_an_expected_audience_override(
                    env.clone(),
                    redirect,
                ),
            ),
        );
        add(
            "id_token_without_the_client_id_is_refused_even_when_it_carries_the_override",
            Box::pin(
                id_token_without_the_client_id_is_refused_even_when_it_carries_the_override(
                    env.clone(),
                    redirect,
                ),
            ),
        );
        add(
            "id_token_signed_outside_the_algorithm_pin_is_refused",
            Box::pin(id_token_signed_outside_the_algorithm_pin_is_refused(
                env.clone(),
                redirect,
            )),
        );
        add(
            "id_token_signed_by_a_key_outside_the_jwks_is_refused/RS256",
            Box::pin(id_token_signed_by_a_key_outside_the_jwks_is_refused(
                env.clone(),
                redirect,
                RS256_ONLY,
                KID_OUTSIDE_JWKS,
            )),
        );
        // RS256+HS256 칸은 없다 — 그 핀은 이제 클라이언트를 만들지 못한다(`unsupported signature algorithm: HS256`,
        // jwt.rs `unsupported_signature_algorithm_is_refused_when_the_validator_is_built`). HS 허용 핀에서 키 조회 전의 HS
        // 거부는 jwt.rs `hs_is_refused_before_any_key_lookup_even_when_allowed` 가 시험 이음매로 잰다.
    }

    let mut failed = Vec::new();
    for (name, scenario) in scenarios {
        match tokio::spawn(scenario).await {
            Ok(()) => println!("scenario {name} ... ok"),
            Err(join) => {
                println!("scenario {name} ... FAILED: {}", panic_text(join));
                failed.push(name);
            }
        }
    }
    assert!(failed.is_empty(), "failed scenarios: {failed:#?}");
}
