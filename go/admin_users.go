package keycloak

import (
	"context"
	"net/http"

	"github.com/Nerzal/gocloak/v13"
)

// UsersResource manages users. Model type: gocloak.User (documented hiding-exception).
type UsersResource struct{ a *AdminClient }

// Create creates a user and returns its new id — the one the answer's Location names, resolved against the request URL
// (the last path segment, in the users collection, percent-decoded); "" when it names none. user.ID is not used.
func (r *UsersResource) Create(ctx context.Context, user gocloak.User) (string, error) {
	tok, err := r.a.writeToken(ctx, user)
	if err != nil {
		return "", err
	}
	return created(ctx, r.a, "", func(ctx context.Context) error {
		_, err := r.a.gc.CreateUser(ctx, tok, r.a.realmPath(), user)
		return err
	})
}

// Get returns a user by id (ErrNotFound if absent). The id is one path segment; "." and ".." are refused (pathSegment).
func (r *UsersResource) Get(ctx context.Context, id string) (*gocloak.User, error) {
	seg, tok, err := r.a.segmentToken(ctx, id)
	if err != nil {
		return nil, err
	}
	return call(ctx, r.a, adminObject, func(ctx context.Context) (*gocloak.User, error) {
		return r.a.gc.GetUserByID(ctx, tok, r.a.realmPath(), seg)
	})
}

// Search finds users by username (optional), with pagination. The username is a substring match (Keycloak's default:
// "ali" finds "alice" and "kalina"); for an exact match use FindByUsername.
func (r *UsersResource) Search(ctx context.Context, username string, first, max int) ([]*gocloak.User, error) {
	tok, err := r.a.token(ctx)
	if err != nil {
		return nil, err
	}
	params := gocloak.GetUsersParams{First: &first, Max: &max}
	if username != "" {
		params.Username = &username
	}
	return call(ctx, r.a, adminArray, func(ctx context.Context) ([]*gocloak.User, error) {
		return r.a.gc.GetUsers(ctx, tok, r.a.realmPath(), params)
	})
}

// FindByUsername returns the user whose username is exactly username (exact=true), or (nil, nil) when there is none.
//
// It takes no page bounds: Keycloak keeps usernames unique within a realm, so an exact match is 0 or 1 users. It still
// asks for max=2 — with max=1 one result could not be told from a truncated list — and when 2 arrive that invariant is
// broken, so it fails with *AdminError HTTP 409 (ErrConflict) instead of picking one. Errors are translated as Search's.
func (r *UsersResource) FindByUsername(ctx context.Context, username string) (*gocloak.User, error) {
	tok, err := r.a.token(ctx)
	if err != nil {
		return nil, err
	}
	exact, first, max := true, 0, 2
	params := gocloak.GetUsersParams{Exact: &exact, First: &first, Max: &max, Username: &username}
	found, err := call(ctx, r.a, adminArray, func(ctx context.Context) ([]*gocloak.User, error) {
		return r.a.gc.GetUsers(ctx, tok, r.a.realmPath(), params)
	})
	switch {
	case err != nil:
		return nil, err
	case len(found) > 1:
		return nil, &AdminError{StatusCode: http.StatusConflict, Msg: "exact username lookup matched more than one user"}
	case len(found) == 1:
		return found[0], nil
	}
	return nil, nil
}

// Update updates the user identified by id. gocloak builds the path from the body's .ID, so the body carries the segment
// sent — the id itself for one of unreserved bytes only (a Keycloak UUID); the body is judged with the id as given.
func (r *UsersResource) Update(ctx context.Context, id string, user gocloak.User) error {
	user.ID = &id
	seg, tok, err := r.a.writeSegmentToken(ctx, id, user)
	if err != nil {
		return err
	}
	user.ID = &seg
	return run(ctx, r.a, func(ctx context.Context) error {
		return r.a.gc.UpdateUser(withoutBody(ctx), tok, r.a.realmPath(), user)
	})
}

// Delete removes a user by id.
func (r *UsersResource) Delete(ctx context.Context, id string) error {
	seg, tok, err := r.a.segmentToken(ctx, id)
	if err != nil {
		return err
	}
	return run(ctx, r.a, func(ctx context.Context) error { return r.a.gc.DeleteUser(withoutBody(ctx), tok, r.a.realmPath(), seg) })
}
