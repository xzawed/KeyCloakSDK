//! `AdminClient::for_realm` — the facade on another realm: every request carries that realm in its path, encoded once, and
//! the bearer granted in the configured realm.

use keycloak_sdk::types::{
    ClientRepresentation, GroupRepresentation, RoleRepresentation, UserRepresentation,
};
use keycloak_sdk::{AdminClient, AdminError, KeycloakClient, KeycloakConfig, KeycloakError};
use std::collections::BTreeSet;
use std::future::Future;
use std::pin::Pin;
use wiremock::matchers::any;
use wiremock::{Mock, MockServer, Request, ResponseTemplate};

const OTHER: &str = "my realm/é";
const SEGMENT: &str = "my%20realm%2F%C3%A9";
const TOKEN_PATH: &str = "/realms/r/protocol/openid-connect/token";

type Outcome<'a> = Pin<Box<dyn Future<Output = Result<(), KeycloakError>> + Send + 'a>>;

/// One facade method: its name, the request after `/admin/realms/<realm>`, and the call.
struct Row {
    name: &'static str,
    want: &'static str,
    call: for<'a> fn(&'a AdminClient) -> Outcome<'a>,
}

/// The method is named once, so a row cannot name one method and call another.
macro_rules! row {
    ($name:ident($($arg:expr),*), $want:literal) => {{
        fn call(a: &AdminClient) -> Outcome<'_> {
            Box::pin(async move { a.$name($($arg),*).await.map(drop) })
        }
        Row { name: stringify!($name), want: $want, call }
    }};
}

fn rows() -> Vec<Row> {
    vec![
        row!(get_realm(), "GET "),
        row!(create_user(UserRepresentation::default()), "POST /users"),
        row!(get_user("x y"), "GET /users/x%20y"),
        row!(search_users(None, 0, 5), "GET /users?first=0&max=5"),
        row!(
            find_user_by_username("alice"),
            "GET /users?exact=true&first=0&max=2&username=alice"
        ),
        row!(
            update_user("x y", UserRepresentation::default()),
            "PUT /users/x%20y"
        ),
        row!(delete_user("x y"), "DELETE /users/x%20y"),
        row!(
            create_client(ClientRepresentation::default()),
            "POST /clients"
        ),
        row!(get_client("x y"), "GET /clients/x%20y"),
        row!(list_clients(0, 5), "GET /clients?first=0&max=5"),
        row!(
            update_client("x y", ClientRepresentation::default()),
            "PUT /clients/x%20y"
        ),
        row!(delete_client("x y"), "DELETE /clients/x%20y"),
        row!(create_role(RoleRepresentation::default()), "POST /roles"),
        row!(get_role("x y"), "GET /roles/x%20y"),
        row!(list_roles(0, 5), "GET /roles?first=0&max=5"),
        row!(
            update_role("x y", RoleRepresentation::default()),
            "PUT /roles/x%20y"
        ),
        row!(delete_role("x y"), "DELETE /roles/x%20y"),
        row!(create_group(GroupRepresentation::default()), "POST /groups"),
        row!(get_group("x y"), "GET /groups/x%20y"),
        row!(list_groups(0, 5), "GET /groups?first=0&max=5"),
        row!(
            update_group("x y", GroupRepresentation::default()),
            "PUT /groups/x%20y"
        ),
        row!(delete_group("x y"), "DELETE /groups/x%20y"),
        row!(
            user_realm_roles("x y"),
            "GET /users/x%20y/role-mappings/realm"
        ),
        row!(
            add_user_realm_roles("x y", vec![]),
            "POST /users/x%20y/role-mappings/realm"
        ),
        row!(
            remove_user_realm_roles("x y", vec![]),
            "DELETE /users/x%20y/role-mappings/realm"
        ),
        row!(
            user_groups("x y", 0, 5),
            "GET /users/x%20y/groups?first=0&max=5"
        ),
        row!(join_group("x y", "g"), "PUT /users/x%20y/groups/g"),
        row!(leave_group("x y", "g"), "DELETE /users/x%20y/groups/g"),
        row!(
            group_members("x y", 0, 5),
            "GET /groups/x%20y/members?first=0&max=5"
        ),
        row!(
            client_roles("x y", 0, 5),
            "GET /clients/x%20y/roles?first=0&max=5"
        ),
        row!(get_client_role("x y", "n"), "GET /clients/x%20y/roles/n"),
        row!(
            create_client_role("x y", RoleRepresentation::default()),
            "POST /clients/x%20y/roles"
        ),
        row!(
            update_client_role("x y", "n", RoleRepresentation::default()),
            "PUT /clients/x%20y/roles/n"
        ),
        row!(
            delete_client_role("x y", "n"),
            "DELETE /clients/x%20y/roles/n"
        ),
        row!(get_client_secret("x y"), "GET /clients/x%20y/client-secret"),
        row!(
            regenerate_client_secret("x y"),
            "POST /clients/x%20y/client-secret"
        ),
        row!(
            user_client_roles("x y", "c"),
            "GET /users/x%20y/role-mappings/clients/c"
        ),
        row!(
            add_user_client_roles("x y", "c", vec![]),
            "POST /users/x%20y/role-mappings/clients/c"
        ),
        row!(
            remove_user_client_roles("x y", "c", vec![]),
            "DELETE /users/x%20y/role-mappings/clients/c"
        ),
        row!(
            reset_user_password("x y", "pw", false),
            "PUT /users/x%20y/reset-password"
        ),
        row!(user_credentials("x y"), "GET /users/x%20y/credentials"),
        row!(
            delete_user_credential("x y", "k"),
            "DELETE /users/x%20y/credentials/k"
        ),
        row!(user_sessions("x y"), "GET /users/x%20y/sessions"),
        row!(logout_user("x y"), "POST /users/x%20y/logout"),
    ]
}

/// The path and query as sent.
fn target(r: &Request) -> String {
    let query = r.url.query().map(|q| format!("?{q}")).unwrap_or_default();
    format!("{}{query}", r.url.path())
}

/// Grants `tokN` in realm `r` (N = the grant's number) and answers any realm's admin paths: a list where the facade reads
/// one, `{"id": "<realm segment>"}` where it reads an object, a `Location` in the posted collection for a create. The
/// bearer `refused` gets 401.
async fn serve(refused: Option<&'static str>) -> MockServer {
    let server = MockServer::start().await;
    let grants = std::sync::atomic::AtomicUsize::new(0);
    let base = server.uri();
    Mock::given(any())
        .respond_with(move |r: &Request| {
            if r.url.path() == TOKEN_PATH {
                let n = 1 + grants.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                return ResponseTemplate::new(200).set_body_json(serde_json::json!({
                    "access_token": format!("tok{n}"), "token_type": "Bearer", "expires_in": 300
                }));
            }
            let path = r.url.path();
            let Some(rest) = path.strip_prefix("/admin/realms/") else {
                return ResponseTemplate::new(404);
            };
            if refused.is_some_and(|t| bearer(r) == format!("Bearer {t}")) {
                return ResponseTemplate::new(401);
            }
            let ends = |tails: &[&str]| tails.iter().any(|t| path.ends_with(t));
            let paged = r.url.query().is_some_and(|q| q.contains("first="));
            let mapping = path.contains("/role-mappings/");
            match r.method.as_str() {
                "GET" if paged || mapping || ends(&["/credentials", "/sessions"]) => {
                    ResponseTemplate::new(200).set_body_json(serde_json::json!([]))
                }
                "GET" => object(rest),
                "POST" if ends(&["/client-secret"]) => object(rest),
                "POST" => ResponseTemplate::new(201)
                    .insert_header("Location", format!("{base}{path}/new-id").as_str()),
                _ => ResponseTemplate::new(204),
            }
        })
        .mount(&server)
        .await;
    server
}

fn object(rest: &str) -> ResponseTemplate {
    let realm = rest.split('/').next();
    ResponseTemplate::new(200).set_body_json(serde_json::json!({ "id": realm }))
}

fn bearer(r: &Request) -> &str {
    r.headers
        .get("authorization")
        .map_or("", |v| v.to_str().unwrap())
}

fn client(server: &MockServer) -> KeycloakClient {
    let config = KeycloakConfig::new(server.uri(), "r", "c")
        .unwrap()
        .with_client_secret("s");
    KeycloakClient::new(config).unwrap()
}

/// `<verb> <target> <bearer>` of the admin requests, and the targets of the rest (the grants).
async fn seen(server: &MockServer) -> (Vec<String>, Vec<String>) {
    let all = server.received_requests().await.unwrap();
    let (admin, rest): (Vec<_>, Vec<_>) = all
        .iter()
        .partition(|r| r.url.path().starts_with("/admin/"));
    (
        admin
            .iter()
            .map(|r| format!("{} {} {}", r.method, target(r), bearer(r)))
            .collect(),
        rest.iter().map(|r| target(r)).collect(),
    )
}

/// The table names every public async method of `AdminClient` but the four on the realm collection — read from the
/// source, so a new method must get a row.
#[test]
fn the_table_covers_every_realm_bound_method() {
    let source = include_str!("../src/admin.rs");
    let facade = source.split("#[cfg(test)]").next().unwrap();
    let mut declared: BTreeSet<&str> = facade
        .split("pub async fn ")
        .skip(1)
        .map(|s| s.split('(').next().unwrap())
        .collect();
    for collection in [
        "create_realm",
        "list_realms",
        "update_realm",
        "delete_realm",
    ] {
        assert!(declared.remove(collection), "{collection}");
    }
    let table: BTreeSet<&str> = rows().iter().map(|r| r.name).collect();
    assert_eq!(table, declared);
    assert_eq!(table.len(), rows().len(), "one row per method");
}

/// Every method through one client: exactly one request each, to the other realm's path, with the token of the one grant
/// made in the configured realm. The original client then still addresses its own realm.
#[tokio::test]
async fn every_method_sends_the_other_realm_with_the_configured_realms_token() {
    let server = serve(None).await;
    let kc = client(&server);
    let view = kc.admin().for_realm(OTHER).unwrap();
    let mut wrong = Vec::new();
    for (i, row) in rows().iter().enumerate() {
        let got = (row.call)(&view).await;
        let (admin, _) = seen(&server).await;
        let (verb, rest) = row.want.split_once(' ').unwrap();
        let want = format!("{verb} /admin/realms/{SEGMENT}{rest} Bearer tok1");
        if got.is_err() || admin.len() != i + 1 || admin.last() != Some(&want) {
            wrong.push(format!(
                "{}: {got:?} · sent {:?} · want {want:?}",
                row.name,
                admin.last()
            ));
        }
    }
    assert!(wrong.is_empty(), "{}", wrong.join("\n"));

    kc.admin().get_user("u1").await.unwrap();
    let (admin, grants) = seen(&server).await;
    assert_eq!(
        admin.last().unwrap(),
        "GET /admin/realms/r/users/u1 Bearer tok1"
    );
    assert_eq!(grants, [TOKEN_PATH]);
}

/// A created id comes from the `Location` in the other realm's own collection.
#[tokio::test]
async fn a_create_returns_the_id_from_the_other_realms_collection() {
    let server = serve(None).await;
    let view = client(&server).admin().for_realm(OTHER).unwrap();
    let ids = [
        view.create_user(Default::default()).await.unwrap(),
        view.create_client(Default::default()).await.unwrap(),
        view.create_group(Default::default()).await.unwrap(),
    ];
    assert_eq!(ids, [(); 3].map(|()| Some("new-id".to_string())));
}

/// A name `KeycloakConfig::new` refuses is refused the same way — variant and text — and nothing is sent.
#[tokio::test]
async fn names_the_config_refuses_are_refused_the_same_way() {
    let server = serve(None).await;
    let kc = client(&server);
    for name in ["", " ", "\t\n", ".", ".."] {
        let config = KeycloakConfig::new(server.uri(), name, "c").unwrap_err();
        let got = kc.admin().for_realm(name).err();
        assert!(
            matches!((&got, &config), (Some(KeycloakError::Config(g)), KeycloakError::Config(w)) if g == w),
            "{name:?}: {got:?}, want {config:?}"
        );
    }
    for name in ["...", "%2e%2e", "r"] {
        assert!(kc.admin().for_realm(name).is_ok(), "{name:?}");
    }
    assert_eq!(seen(&server).await, (vec![], vec![]));
}

/// Two other realms and the client's own at once: every answer comes from the realm it was asked of, on one grant.
#[tokio::test]
async fn concurrent_realms_do_not_mix() {
    let server = serve(None).await;
    let kc = std::sync::Arc::new(client(&server));
    let mut calls = tokio::task::JoinSet::new();
    for i in 0..60 {
        let kc = kc.clone();
        calls.spawn(async move {
            let realm = ["r", "one", "two"][i % 3];
            let user = if realm == "r" {
                kc.admin().get_user("u1").await
            } else {
                kc.admin().for_realm(realm).unwrap().get_user("u1").await
            };
            assert_eq!(user.unwrap().id.as_deref(), Some(realm));
        });
    }
    while let Some(done) = calls.join_next().await {
        done.unwrap();
    }
    let (admin, grants) = seen(&server).await;
    assert_eq!((admin.len(), grants.len()), (60, 1));
}

/// A 401 on the other realm drops the shared token: the original client's next call grants anew.
#[tokio::test]
async fn a_401_on_the_other_realm_invalidates_the_shared_token() {
    let server = serve(Some("tok1")).await;
    let kc = client(&server);
    let err = kc.admin().for_realm("other").unwrap().get_user("u1").await;
    assert!(
        matches!(
            err,
            Err(KeycloakError::Admin(AdminError::Other { status: 401 }))
        ),
        "{err:?}"
    );
    kc.admin().get_user("u1").await.unwrap();
    let (admin, grants) = seen(&server).await;
    assert_eq!(
        admin,
        [
            "GET /admin/realms/other/users/u1 Bearer tok1",
            "GET /admin/realms/r/users/u1 Bearer tok2"
        ]
    );
    assert_eq!(grants.len(), 2);
}

/// The realm collection is not realm-bound, and `raw()` is the same client.
#[tokio::test]
async fn the_realm_collection_and_raw_are_unchanged() {
    let server = serve(None).await;
    let kc = client(&server);
    let view = kc.admin().for_realm(OTHER).unwrap();
    view.delete_realm("gone").await.unwrap();
    let (admin, _) = seen(&server).await;
    assert_eq!(admin, ["DELETE /admin/realms/gone Bearer tok1"]);
    assert!(std::ptr::eq(view.raw(), kc.admin().raw()));
}
