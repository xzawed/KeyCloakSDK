package keycloak

import (
	"context"
	"net/http"
	"testing"

	"github.com/Nerzal/gocloak/v13"
)

// The empty role list — Keycloak 26.6 reads a role-mapping DELETE whose body is `null`, empty or absent as "every mapping
// at that path" and answers 204 (measured on a real server); `[]` removes nothing. A nil slice is Go's ordinary empty slice, and
// encoding/json writes it as null — so each of the calls sends the literal `[]` for both.
var roleListWrites = []struct {
	name, method, target string
	call                 func(context.Context, *AdminClient, []gocloak.Role) error
}{
	{"Users.AddRealmRoles", http.MethodPost, relRolesPath, func(ctx context.Context, a *AdminClient, roles []gocloak.Role) error {
		return a.Users.AddRealmRoles(ctx, "u 1", roles)
	}},
	{"Users.RemoveRealmRoles", http.MethodDelete, relRolesPath, func(ctx context.Context, a *AdminClient, roles []gocloak.Role) error {
		return a.Users.RemoveRealmRoles(ctx, "u 1", roles)
	}},
	{"Users.AddClientRoles", http.MethodPost, subMappingPath, func(ctx context.Context, a *AdminClient, roles []gocloak.Role) error {
		return a.Users.AddClientRoles(ctx, "u 1", "c 1", roles)
	}},
	{"Users.RemoveClientRoles", http.MethodDelete, subMappingPath, func(ctx context.Context, a *AdminClient, roles []gocloak.Role) error {
		return a.Users.RemoveClientRoles(ctx, "u 1", "c 1", roles)
	}},
}

func TestUsersRoleWritesSendAnEmptyListAsAnEmptyArray(t *testing.T) {
	for _, w := range roleListWrites {
		for name, roles := range map[string][]gocloak.Role{"nil": nil, "empty": {}} {
			t.Run(w.name+"/"+name, func(t *testing.T) {
				a, s := newRelationsAdmin(t, w.method, w.target, http.StatusNoContent, "")
				if err := w.call(context.Background(), a, roles); err != nil {
					t.Fatal(err)
				}
				if r := s.only(t); r.body != "[]" {
					t.Fatalf("body = %q, want the literal []", r.body)
				}
			})
		}
	}
}
