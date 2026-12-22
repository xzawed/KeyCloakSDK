//go:build integration

package integration

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"testing"

	"github.com/Nerzal/gocloak/v13"
	keycloak "github.com/xzawed/KeyCloakSDK/go"
)

// TestE2EAdminSubresources — the fifteen client-role · client-secret · user-credential · session calls against the real
// server, on a client and a user of its own. Each write is read back. The second mapped role shows that an empty list
// removes nothing: Keycloak reads a `null` body as "every mapping" (admin_empty_role_list_test.go in the SDK module).
func TestE2EAdminSubresources(t *testing.T) {
	ctx := context.Background()
	serverURL := keycloakURL(t)
	client, err := keycloak.New(keycloak.Config{
		ServerURL: serverURL, Realm: "it-realm", ClientID: "it-client", ClientSecret: "it-secret",
	})
	if err != nil {
		t.Fatalf("new client: %v", err)
	}
	defer func() { _ = client.Close() }()
	admin, err := client.Admin(ctx)
	if err != nil {
		t.Fatalf("admin: %v", err)
	}
	must := func(what string, err error) {
		t.Helper()
		if err != nil {
			t.Fatalf("%s: %v", what, err)
		}
	}

	suffix := randomHex(t, 4)
	clientName, username := "e2e-sub-client-"+suffix, "e2e-sub-user-"+suffix
	cid, err := admin.Clients.Create(ctx, gocloak.Client{
		ClientID: &clientName, Enabled: gocloak.BoolP(true), PublicClient: gocloak.BoolP(false),
		DirectAccessGrantsEnabled: gocloak.BoolP(true),
	})
	must("clients.Create", err)
	defer func() {
		if err := admin.Clients.Delete(ctx, cid); err != nil && !errors.Is(err, keycloak.ErrNotFound) {
			t.Errorf("client cleanup: %v", err)
		}
	}()
	// Email and names are set: without them the realm's user profile refuses the password login ("not fully set up").
	uid, err := admin.Users.Create(ctx, gocloak.User{
		Username: &username, Enabled: gocloak.BoolP(true), Email: gocloak.StringP(username + "@example.com"),
		EmailVerified: gocloak.BoolP(true), FirstName: gocloak.StringP("E"), LastName: gocloak.StringP("Sub"),
	})
	must("users.Create", err)
	defer func() {
		if err := admin.Users.Delete(ctx, uid); err != nil && !errors.Is(err, keycloak.ErrNotFound) {
			t.Errorf("user cleanup: %v", err)
		}
	}()

	// Client roles: create → conflict → get → rename → list. The names need encoding, so the path is one segment on a real
	// server too.
	const oldName, newName, kept = "a/b role", "c/d role", "kept"
	must("clients.CreateRole", admin.Clients.CreateRole(ctx, cid, gocloak.Role{Name: gocloak.StringP(oldName)}))
	must("clients.CreateRole(kept)", admin.Clients.CreateRole(ctx, cid, gocloak.Role{Name: gocloak.StringP(kept)}))
	if err := admin.Clients.CreateRole(ctx, cid, gocloak.Role{Name: gocloak.StringP(oldName)}); !errors.Is(err, keycloak.ErrConflict) {
		t.Fatalf("a second role of that name must be ErrConflict, got %v", err)
	}
	role, err := admin.Clients.GetRole(ctx, cid, oldName)
	must("clients.GetRole", err)
	renamed := *role
	renamed.Name = gocloak.StringP(newName)
	must("clients.UpdateRole", admin.Clients.UpdateRole(ctx, cid, oldName, renamed))
	if _, err := admin.Clients.GetRole(ctx, cid, oldName); !errors.Is(err, keycloak.ErrNotFound) {
		t.Fatalf("the old name must be ErrNotFound after the rename, got %v", err)
	}
	role, err = admin.Clients.GetRole(ctx, cid, newName)
	must("clients.GetRole(new name)", err)
	keptRole, err := admin.Clients.GetRole(ctx, cid, kept)
	must("clients.GetRole(kept)", err)
	names := func(rs []*gocloak.Role) map[string]bool {
		out := map[string]bool{}
		for _, r := range rs {
			out[gocloak.PString(r.Name)] = true
		}
		return out
	}
	roles, err := admin.Clients.Roles(ctx, cid)
	must("clients.Roles", err)
	if n := names(roles); len(n) != 2 || !n[newName] || !n[kept] {
		t.Fatalf("clients.Roles = %v, want the two roles", n)
	}

	// Mapping: add both → an empty and a nil list remove nothing → remove one → the other stays.
	mapped := func() map[string]bool {
		t.Helper()
		rs, err := admin.Users.ClientRoles(ctx, uid, cid)
		must("users.ClientRoles", err)
		return names(rs)
	}
	if n := mapped(); len(n) != 0 {
		t.Fatalf("mapped before AddClientRoles: %v", n)
	}
	must("users.AddClientRoles(nil)", admin.Users.AddClientRoles(ctx, uid, cid, nil))
	must("users.AddClientRoles", admin.Users.AddClientRoles(ctx, uid, cid, []gocloak.Role{*role, *keptRole}))
	must("users.RemoveClientRoles(nil)", admin.Users.RemoveClientRoles(ctx, uid, cid, nil))
	must("users.RemoveClientRoles(empty)", admin.Users.RemoveClientRoles(ctx, uid, cid, []gocloak.Role{}))
	if n := mapped(); len(n) != 2 {
		t.Fatalf("an empty list must remove nothing, mapped = %v", n)
	}
	must("users.RemoveClientRoles", admin.Users.RemoveClientRoles(ctx, uid, cid, []gocloak.Role{*role}))
	if n := mapped(); len(n) != 1 || !n[kept] {
		t.Fatalf("mapped after RemoveClientRoles = %v, want only %s", n, kept)
	}
	// The same for the realm mappings: a new user holds the realm's default role, which a `null` body would remove.
	before, err := admin.Users.RealmRoles(ctx, uid)
	must("users.RealmRoles", err)
	if len(before) == 0 {
		t.Fatal("the new user has no realm role — the empty-list check below would prove nothing")
	}
	must("users.RemoveRealmRoles(nil)", admin.Users.RemoveRealmRoles(ctx, uid, nil))
	if after, err := admin.Users.RealmRoles(ctx, uid); err != nil || len(after) != len(before) {
		t.Fatalf("RemoveRealmRoles(nil) changed the realm mappings: %d → %d (%v)", len(before), len(after), err)
	}
	must("clients.DeleteRole", admin.Clients.DeleteRole(ctx, cid, newName))
	if _, err := admin.Clients.GetRole(ctx, cid, newName); !errors.Is(err, keycloak.ErrNotFound) {
		t.Fatalf("clients.GetRole after DeleteRole must be ErrNotFound, got %v", err)
	}

	// Secret: get → regenerate → get returns the new one. No message prints a value.
	first, err := admin.Clients.GetSecret(ctx, cid)
	must("clients.GetSecret", err)
	second, err := admin.Clients.RegenerateSecret(ctx, cid)
	must("clients.RegenerateSecret", err)
	third, err := admin.Clients.GetSecret(ctx, cid)
	must("clients.GetSecret(again)", err)
	oldSecret, newSecret := gocloak.PString(first.Value), gocloak.PString(second.Value)
	if oldSecret == "" || newSecret == "" || oldSecret == newSecret || gocloak.PString(third.Value) != newSecret {
		t.Fatal("RegenerateSecret must return a new secret, and GetSecret that one afterwards")
	}

	// Password → login → sessions → logout → no sessions → delete the credential.
	password := "e2e-" + randomHex(t, 12)
	must("users.ResetPassword", admin.Users.ResetPassword(ctx, uid, password, false))
	creds, err := admin.Users.Credentials(ctx, uid)
	must("users.Credentials", err)
	if len(creds) != 1 || gocloak.PString(creds[0].Type) != "password" || gocloak.PString(creds[0].ID) == "" || creds[0].Value != nil {
		t.Fatalf("users.Credentials: %d entries, want one password with an id and no value", len(creds))
	}
	login := func(secret string) int {
		t.Helper()
		resp, err := http.PostForm(serverURL+"/realms/it-realm/protocol/openid-connect/token", url.Values{
			"grant_type": {"password"}, "client_id": {clientName}, "client_secret": {secret},
			"username": {username}, "password": {password},
		})
		if err != nil {
			t.Fatalf("password login: %v", err)
		}
		defer func() { _ = resp.Body.Close() }()
		var refusal struct {
			Error string `json:"error"`
		}
		_ = json.NewDecoder(resp.Body).Decode(&refusal)
		t.Logf("password login: HTTP %d %s", resp.StatusCode, refusal.Error)
		return resp.StatusCode
	}
	if code := login(oldSecret); code != http.StatusUnauthorized {
		t.Fatalf("the replaced secret must be refused with 401, got %d", code)
	}
	if code := login(newSecret); code != http.StatusOK {
		t.Fatalf("password login: HTTP %d", code)
	}
	sessions, err := admin.Users.Sessions(ctx, uid)
	must("users.Sessions", err)
	if len(sessions) != 1 || gocloak.PString(sessions[0].Username) != username {
		t.Fatalf("users.Sessions: %d, want the one login", len(sessions))
	}
	must("users.Logout", admin.Users.Logout(ctx, uid))
	if sessions, err = admin.Users.Sessions(ctx, uid); err != nil || len(sessions) != 0 {
		t.Fatalf("users.Sessions after Logout: %d (%v), want none", len(sessions), err)
	}
	must("users.DeleteCredential", admin.Users.DeleteCredential(ctx, uid, *creds[0].ID))
	if creds, err := admin.Users.Credentials(ctx, uid); err != nil || len(creds) != 0 {
		t.Fatalf("users.Credentials after DeleteCredential: %d (%v), want none", len(creds), err)
	}
	if err := admin.Users.DeleteCredential(ctx, uid, *creds[0].ID); !errors.Is(err, keycloak.ErrNotFound) {
		t.Fatalf("a second DeleteCredential must be ErrNotFound, got %v", err)
	}
}
