package keycloak

import (
	"context"

	"github.com/Nerzal/gocloak/v13"
)

// GroupsResource manages groups.
type GroupsResource struct{ a *AdminClient }

// Create creates a group and returns its new id — the one the answer's Location names, resolved against the request URL
// (the last path segment, in the groups collection, percent-decoded); "" when it names none. group.ID is not used.
func (r *GroupsResource) Create(ctx context.Context, group gocloak.Group) (string, error) {
	tok, err := r.a.writeToken(ctx, group)
	if err != nil {
		return "", err
	}
	return created(ctx, r.a, "", func(ctx context.Context) error {
		_, err := r.a.gc.CreateGroup(ctx, tok, r.a.realmPath(), group)
		return err
	})
}

// Get returns a group by id; ErrNotFound if absent. The id is one path segment; "." and ".." are refused (pathSegment).
func (r *GroupsResource) Get(ctx context.Context, id string) (*gocloak.Group, error) {
	seg, tok, err := r.a.segmentToken(ctx, id)
	if err != nil {
		return nil, err
	}
	return call(ctx, r.a, adminObject, func(ctx context.Context) (*gocloak.Group, error) {
		return r.a.gc.GetGroup(ctx, tok, r.a.realmPath(), seg)
	})
}

// List returns top-level groups with pagination.
func (r *GroupsResource) List(ctx context.Context, first, max int) ([]*gocloak.Group, error) {
	tok, err := r.a.token(ctx)
	if err != nil {
		return nil, err
	}
	params := gocloak.GetGroupsParams{First: &first, Max: &max}
	return call(ctx, r.a, adminArray, func(ctx context.Context) ([]*gocloak.Group, error) {
		return r.a.gc.GetGroups(ctx, tok, r.a.realmPath(), params)
	})
}

// Update replaces the group identified by id (rename by giving the new name in group.Name).
//
// ⚠️ id **must be injected** into the body — gocloak's UpdateGroup builds the path from the body's .ID,
// and when that is empty it dies before HTTP with an `errors.Wrap` (= not an APIError), so `toSDKError`
// misclassifies it as a TransportError rather than an AdminError. It is the same shape as users/clients — the body
// carries the segment sent, as in Users.Update.
func (r *GroupsResource) Update(ctx context.Context, id string, group gocloak.Group) error {
	group.ID = &id
	seg, tok, err := r.a.writeSegmentToken(ctx, id, group)
	if err != nil {
		return err
	}
	group.ID = &seg
	return run(ctx, r.a, func(ctx context.Context) error {
		return r.a.gc.UpdateGroup(withoutBody(ctx), tok, r.a.realmPath(), group)
	})
}

// Delete removes a group by id.
func (r *GroupsResource) Delete(ctx context.Context, id string) error {
	seg, tok, err := r.a.segmentToken(ctx, id)
	if err != nil {
		return err
	}
	return run(ctx, r.a, func(ctx context.Context) error {
		return r.a.gc.DeleteGroup(withoutBody(ctx), tok, r.a.realmPath(), seg)
	})
}

// Members returns the group's member users, with pagination (GET …/groups/{id}/members?first&max). ErrNotFound if the
// group is absent. The id is one path segment; "." and ".." are refused (pathSegment).
func (r *GroupsResource) Members(ctx context.Context, groupID string, first, max int) ([]*gocloak.User, error) {
	seg, tok, err := r.a.segmentToken(ctx, groupID)
	if err != nil {
		return nil, err
	}
	params := gocloak.GetGroupsParams{First: &first, Max: &max}
	return call(ctx, r.a, adminArray, func(ctx context.Context) ([]*gocloak.User, error) {
		return r.a.gc.GetGroupMembers(ctx, tok, r.a.realmPath(), seg, params)
	})
}
