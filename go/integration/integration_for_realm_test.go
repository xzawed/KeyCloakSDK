//go:build integration

package integration

import (
	"context"
	"errors"
	"testing"

	"github.com/Nerzal/gocloak/v13"
	keycloak "github.com/xzawed/KeyCloakSDK/go"
)

// TestE2EAdminForRealm — a service account in master creates, reads and deletes a user in it-realm through
// AdminClient.ForRealm. The user is not in master (the client's own realm), and it-realm's own admin client sees it.
func TestE2EAdminForRealm(t *testing.T) {
	ctx := context.Background()
	adminOf := func(realm, id, secret string) *keycloak.AdminClient {
		t.Helper()
		c, err := keycloak.New(keycloak.Config{ServerURL: keycloakURL(t), Realm: realm, ClientID: id, ClientSecret: secret})
		if err != nil {
			t.Fatalf("new client in %s: %v", realm, err)
		}
		t.Cleanup(func() { _ = c.Close() })
		a, err := c.Admin(ctx)
		if err != nil {
			t.Fatalf("admin in %s: %v", realm, err)
		}
		return a
	}
	master := adminOf("master", masterAdminClientID, masterAdminClientSecret)
	other, err := master.ForRealm("it-realm")
	if err != nil {
		t.Fatalf("ForRealm: %v", err)
	}

	name := "e2e-for-realm-" + randomHex(t, 4)
	uid, err := other.Users.Create(ctx, gocloak.User{Username: gocloak.StringP(name), Enabled: gocloak.BoolP(true)})
	if err != nil || uid == "" {
		t.Fatalf("create through the view: %q %v", uid, err)
	}
	defer func() {
		if err := other.Users.Delete(ctx, uid); err != nil && !errors.Is(err, keycloak.ErrNotFound) {
			t.Errorf("user cleanup: %v", err)
		}
	}()
	for who, users := range map[string]*keycloak.UsersResource{
		"the view":           other.Users,
		"it-realm's own one": adminOf("it-realm", "it-client", "it-secret").Users,
	} {
		if u, err := users.Get(ctx, uid); err != nil || u.Username == nil || *u.Username != name {
			t.Fatalf("get through %s: %+v %v", who, u, err)
		}
	}
	if _, err := master.Users.Get(ctx, uid); !errors.Is(err, keycloak.ErrNotFound) {
		t.Fatalf("the user must not be in master, got %v", err)
	}
	if err := other.Users.Delete(ctx, uid); err != nil {
		t.Fatalf("delete through the view: %v", err)
	}
	if _, err := other.Users.Get(ctx, uid); !errors.Is(err, keycloak.ErrNotFound) {
		t.Fatalf("get after delete must be ErrNotFound, got %v", err)
	}
}
