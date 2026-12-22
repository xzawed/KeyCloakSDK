//go:build integration

package integration

import (
	"context"
	"errors"
	"testing"

	"github.com/Nerzal/gocloak/v13"
	keycloak "github.com/xzawed/KeyCloakSDK/go"
)

// TestE2EAdminRelations — the seven relation calls against the real server: a realm role mapped to a user and unmapped
// (Users.RealmRoles · AddRealmRoles · RemoveRealmRoles), a user joining and leaving a group (Users.Groups · JoinGroup ·
// LeaveGroup · Groups.Members). Each write is read back both ways. The role is passed as Roles.Get returns it (id and
// name both set) — the shape the facade documents.
func TestE2EAdminRelations(t *testing.T) {
	ctx := context.Background()
	client, err := keycloak.New(keycloak.Config{
		ServerURL: keycloakURL(t), Realm: "it-realm", ClientID: "it-client", ClientSecret: "it-secret",
	})
	if err != nil {
		t.Fatalf("new client: %v", err)
	}
	defer func() { _ = client.Close() }()
	admin, err := client.Admin(ctx)
	if err != nil {
		t.Fatalf("admin: %v", err)
	}

	suffix := randomHex(t, 4)
	uid, err := admin.Users.Create(ctx, gocloak.User{Username: gocloak.StringP("e2e-rel-user-" + suffix), Enabled: gocloak.BoolP(true)})
	if err != nil || uid == "" {
		t.Fatalf("users.Create: %q %v", uid, err)
	}
	defer func() {
		if err := admin.Users.Delete(ctx, uid); err != nil && !errors.Is(err, keycloak.ErrNotFound) {
			t.Errorf("user cleanup: %v", err)
		}
	}()
	roleName := "e2e-rel-role-" + suffix
	if err := admin.Roles.Create(ctx, gocloak.Role{Name: gocloak.StringP(roleName)}); err != nil {
		t.Fatalf("roles.Create: %v", err)
	}
	defer func() {
		if err := admin.Roles.Delete(ctx, roleName); err != nil && !errors.Is(err, keycloak.ErrNotFound) {
			t.Errorf("role cleanup: %v", err)
		}
	}()
	role, err := admin.Roles.Get(ctx, roleName)
	if err != nil || role.ID == nil || role.Name == nil {
		t.Fatalf("roles.Get: %+v %v", role, err)
	}
	hasRole := func() bool {
		t.Helper()
		rs, err := admin.Users.RealmRoles(ctx, uid)
		if err != nil {
			t.Fatalf("users.RealmRoles: %v", err)
		}
		return listed(rs, func(r *gocloak.Role) bool { return r.Name != nil && *r.Name == roleName })
	}

	// realm role mapping: add → listed → remove → not listed.
	if hasRole() {
		t.Fatalf("users.RealmRoles: %s is mapped before AddRealmRoles", roleName)
	}
	if err := admin.Users.AddRealmRoles(ctx, uid, []gocloak.Role{*role}); err != nil {
		t.Fatalf("users.AddRealmRoles: %v", err)
	}
	if !hasRole() {
		t.Fatalf("users.RealmRoles: %s is not listed after AddRealmRoles", roleName)
	}
	if err := admin.Users.RemoveRealmRoles(ctx, uid, []gocloak.Role{*role}); err != nil {
		t.Fatalf("users.RemoveRealmRoles: %v", err)
	}
	if hasRole() {
		t.Fatalf("users.RealmRoles: %s is still listed after RemoveRealmRoles", roleName)
	}

	// group membership: join → the user's groups and the group's members both hold it → leave → neither does.
	gid, err := admin.Groups.Create(ctx, gocloak.Group{Name: gocloak.StringP("e2e-rel-group-" + suffix)})
	if err != nil || gid == "" {
		t.Fatalf("groups.Create: %q %v", gid, err)
	}
	defer func() {
		if err := admin.Groups.Delete(ctx, gid); err != nil && !errors.Is(err, keycloak.ErrNotFound) {
			t.Errorf("group cleanup: %v", err)
		}
	}()
	membership := func() (inUserGroups, inMembers bool) {
		t.Helper()
		gs, err := admin.Users.Groups(ctx, uid, 0, 100)
		if err != nil {
			t.Fatalf("users.Groups: %v", err)
		}
		ms, err := admin.Groups.Members(ctx, gid, 0, 100)
		if err != nil {
			t.Fatalf("groups.Members: %v", err)
		}
		return listed(gs, func(g *gocloak.Group) bool { return g.ID != nil && *g.ID == gid }),
			listed(ms, func(u *gocloak.User) bool { return u.ID != nil && *u.ID == uid })
	}
	if g, m := membership(); g || m {
		t.Fatalf("membership before JoinGroup: user's groups %v · group's members %v", g, m)
	}
	if err := admin.Users.JoinGroup(ctx, uid, gid); err != nil {
		t.Fatalf("users.JoinGroup: %v", err)
	}
	if g, m := membership(); !g || !m {
		t.Fatalf("membership after JoinGroup: user's groups %v · group's members %v, want both", g, m)
	}
	if err := admin.Users.LeaveGroup(ctx, uid, gid); err != nil {
		t.Fatalf("users.LeaveGroup: %v", err)
	}
	if g, m := membership(); g || m {
		t.Fatalf("membership after LeaveGroup: user's groups %v · group's members %v, want neither", g, m)
	}
}
