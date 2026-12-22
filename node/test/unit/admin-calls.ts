/**
 * Every public method of the admin facade's five resources, with arguments — shared by the tests that run one check over
 * all of them (`admin-caller-signal.test.ts` · `admin-other-realm.test.ts`). `admin-caller-signal.test.ts` fails when a
 * public method is missing here.
 */
import type { AdminResources } from '../../src/index.js'

/** The request paths whose 2xx answer must be a JSON array (the facade refuses another shape). */
export const LIST =
  /\/(users|groups|roles|members|realm|clients|credentials|sessions|c1)\/?$|\/admin\/realms\/$/

const ROLE = [{ id: 'i', name: 'n' }]

/** One argument list per public resource method. */
export const CALLS: {
  [R in keyof AdminResources]: Record<string, (a: AdminResources) => Promise<unknown>>
} = {
  users: {
    create: (a) => a.users.create({ username: 'u' }),
    get: (a) => a.users.get('u1'),
    search: (a) => a.users.search('u'),
    findByUsername: (a) => a.users.findByUsername('u'),
    update: (a) => a.users.update('u1', {}),
    delete: (a) => a.users.delete('u1'),
    realmRoles: (a) => a.users.realmRoles('u1'),
    addRealmRoles: (a) => a.users.addRealmRoles('u1', ROLE),
    removeRealmRoles: (a) => a.users.removeRealmRoles('u1', ROLE),
    clientRoles: (a) => a.users.clientRoles('u1', 'c1'),
    addClientRoles: (a) => a.users.addClientRoles('u1', 'c1', ROLE),
    removeClientRoles: (a) => a.users.removeClientRoles('u1', 'c1', ROLE),
    groups: (a) => a.users.groups('u1'),
    joinGroup: (a) => a.users.joinGroup('u1', 'g1'),
    leaveGroup: (a) => a.users.leaveGroup('u1', 'g1'),
    resetPassword: (a) => a.users.resetPassword('u1', 'p', false),
    credentials: (a) => a.users.credentials('u1'),
    deleteCredential: (a) => a.users.deleteCredential('u1', 'x1'),
    sessions: (a) => a.users.sessions('u1'),
    logout: (a) => a.users.logout('u1'),
  },
  clients: {
    create: (a) => a.clients.create({ clientId: 'c' }),
    get: (a) => a.clients.get('x1'),
    findByClientId: (a) => a.clients.findByClientId('c'),
    update: (a) => a.clients.update('x1', {}),
    delete: (a) => a.clients.delete('x1'),
    roles: (a) => a.clients.roles('x1'),
    getRole: (a) => a.clients.getRole('x1', 'n'),
    createRole: (a) => a.clients.createRole('x1', { name: 'n' }),
    updateRole: (a) => a.clients.updateRole('x1', 'n', {}),
    deleteRole: (a) => a.clients.deleteRole('x1', 'n'),
    getSecret: (a) => a.clients.getSecret('x1'),
    regenerateSecret: (a) => a.clients.regenerateSecret('x1'),
  },
  realms: {
    create: (a) => a.realms.create({ realm: 'n' }),
    get: (a) => a.realms.get('n'),
    list: (a) => a.realms.list(),
    update: (a) => a.realms.update('n', {}),
    delete: (a) => a.realms.delete('n'),
  },
  roles: {
    create: (a) => a.roles.create({ name: 'n' }),
    get: (a) => a.roles.get('n'),
    list: (a) => a.roles.list(),
    update: (a) => a.roles.update('n', {}),
    delete: (a) => a.roles.delete('n'),
  },
  groups: {
    create: (a) => a.groups.create({ name: 'n' }),
    get: (a) => a.groups.get('g1'),
    list: (a) => a.groups.list(),
    update: (a) => a.groups.update('g1', {}),
    delete: (a) => a.groups.delete('g1'),
    members: (a) => a.groups.members('g1'),
  },
}

/** {@link CALLS} as `[name, run]` rows. */
export const ALL = Object.entries(CALLS).flatMap(([resource, methods]) =>
  Object.entries(methods).map(([method, run]) => [`${resource}.${method}`, run] as const),
)
