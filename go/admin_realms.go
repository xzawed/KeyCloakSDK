package keycloak

import (
	"context"

	"github.com/Nerzal/gocloak/v13"
)

// RealmsResource manages realms. It is not realm-scoped: methods take the target
// realm name (Create's representation carries the new realm's name).
type RealmsResource struct{ a *AdminClient }

// Create creates a new realm (representation.Realm is the new realm's name).
func (r *RealmsResource) Create(ctx context.Context, realm gocloak.RealmRepresentation) error {
	tok, err := r.a.writeToken(ctx, realm)
	if err != nil {
		return err
	}
	_, err = call(ctx, r.a, adminNoBody, func(ctx context.Context) (string, error) {
		return r.a.gc.CreateRealm(withoutBody(ctx), tok, realm)
	})
	return err
}

// Get returns a realm by name; ErrNotFound if absent. The name is one path segment; "." and ".." are refused
// (pathSegment).
func (r *RealmsResource) Get(ctx context.Context, realmName string) (*gocloak.RealmRepresentation, error) {
	seg, tok, err := r.a.segmentToken(ctx, realmName)
	if err != nil {
		return nil, err
	}
	return call(ctx, r.a, adminObject, func(ctx context.Context) (*gocloak.RealmRepresentation, error) {
		return r.a.gc.GetRealm(ctx, tok, seg)
	})
}

// List returns every realm the caller can see. A service account normally sees
// only the realms its roles reach — do not assume the full set.
func (r *RealmsResource) List(ctx context.Context) ([]*gocloak.RealmRepresentation, error) {
	tok, err := r.a.token(ctx)
	if err != nil {
		return nil, err
	}
	return call(ctx, r.a, adminArray, func(ctx context.Context) ([]*gocloak.RealmRepresentation, error) {
		return r.a.gc.GetRealms(ctx, tok)
	})
}

// Update replaces the realm addressed by its CURRENT name; rename by giving the
// new name in realm.Realm.
//
// ⚠️ **It does not go through gocloak's UpdateRealm**, which builds the path from the body's `.Realm`
// (`Put(getAdminRealmURL(PString(realm.Realm)))`), so path and body cannot be separated, and therefore **a rename cannot be
// expressed** — Ruby, .NET and PHP all use `PUT /admin/realms/{current name}` + the body as-is, so a rename works. To hold
// the §4 isomorphism this is the SDK's own request (AdminClient.put), as Clients.UpdateRole is.
func (r *RealmsResource) Update(ctx context.Context, realmName string, realm gocloak.RealmRepresentation) error {
	seg, tok, err := r.a.writeSegmentToken(ctx, realmName, realm)
	if err != nil {
		return err
	}
	return run(ctx, r.a, func(ctx context.Context) error { return r.a.put(ctx, tok, seg, realm) })
}

// Delete removes a realm by name.
func (r *RealmsResource) Delete(ctx context.Context, realmName string) error {
	seg, tok, err := r.a.segmentToken(ctx, realmName)
	if err != nil {
		return err
	}
	return run(ctx, r.a, func(ctx context.Context) error { return r.a.gc.DeleteRealm(withoutBody(ctx), tok, seg) })
}
