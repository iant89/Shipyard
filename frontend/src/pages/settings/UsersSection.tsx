import { useState } from 'react';
import {
  AlertDialog, Badge, Button, Card, Dialog, Form, Icon, Input, OverflowMenu, PasswordInput, SegmentedButton, Table, Text, type TableColumn,
} from '@enterprise-ui/react';
import { api } from '../../services/api';
import { useAsyncAction } from '../../hooks/useAsyncAction';
import { useResource } from '../../hooks/useResource';
import { useSession } from '../../state/session';
import type { UserRole, UserView } from '../../services/types';
import { formatDateTime, relativeTime } from '../../services/format';

export const ROLE_LABEL: Record<UserRole, string> = { ADMINISTRATOR: 'Administrator', DEVELOPER: 'Developer' };

const ROLE_HELP: Record<UserRole, string> = {
  ADMINISTRATOR: 'Everything, including platform settings, users and Shipyard updates.',
  DEVELOPER: 'Adds, deploys and manages applications. Cannot change platform settings, users or Shipyard itself.',
};

/** People who can sign in to Shipyard, with their role. Administrators only. */
export function UsersSection() {
  const { status } = useSession();
  const users = useResource(() => api.users.list(), []);
  const { busy, run } = useAsyncAction();
  const [adding, setAdding] = useState(false);
  const [resetting, setResetting] = useState<UserView | null>(null);
  const [removing, setRemoving] = useState<UserView | null>(null);
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [role, setRole] = useState<UserRole>('DEVELOPER');
  const me = status?.username;
  const admins = (users.data ?? []).filter((u) => u.role === 'ADMINISTRATOR').length;

  const closeAdd = () => {
    setAdding(false);
    setUsername('');
    setPassword('');
    setRole('DEVELOPER');
  };
  const add = async (e: React.FormEvent) => {
    e.preventDefault();
    const u = await run('add', () => api.users.create(username.trim(), password, role), (r) => `${r.username} added`);
    if (u) {
      closeAdd();
      users.reload();
    }
  };
  const resetPassword = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!resetting) return;
    const ok = await run('reset', () => api.users.resetPassword(resetting.id, password).then(() => true), `New password set for ${resetting.username}`);
    if (ok) {
      setResetting(null);
      setPassword('');
    }
  };

  const columns: TableColumn<UserView>[] = [
    { id: 'username', header: 'User', rowHeader: true, accessor: 'username',
      cell: (u) => <span className="sy-row"><strong>{u.username}</strong>{u.username === me && <Badge tone="information">You</Badge>}</span> },
    { id: 'role', header: 'Role', cell: (u) => <Badge tone={u.role === 'ADMINISTRATOR' ? 'success' : 'neutral'}>{ROLE_LABEL[u.role]}</Badge> },
    { id: 'login', header: 'Last sign-in', cell: (u) => (u.lastLoginAt ? <span title={formatDateTime(u.lastLoginAt)}>{relativeTime(u.lastLoginAt)}</span> : <Text tone="secondary">Never</Text>) },
    { id: 'created', header: 'Added', cell: (u) => formatDateTime(u.createdAt) },
    {
      id: 'actions', header: 'Actions', align: 'end',
      cell: (u) => {
        const self = u.username === me;
        const lastAdmin = u.role === 'ADMINISTRATOR' && admins <= 1;
        const other: UserRole = u.role === 'ADMINISTRATOR' ? 'DEVELOPER' : 'ADMINISTRATOR';
        return (
          <OverflowMenu
            label={`Actions for ${u.username}`}
            placement="bottom-end"
            items={[
              { id: 'role', label: `Make ${ROLE_LABEL[other].toLowerCase()}`, icon: <Icon name="key" />, disabled: self || lastAdmin },
              { id: 'password', label: 'Set a new password', icon: <Icon name="edit" />, disabled: self },
              { type: 'separator' },
              { id: 'remove', label: 'Remove user', icon: <Icon name="delete" />, destructive: true, disabled: self || lastAdmin },
            ]}
            onAction={(action) => {
              if (action === 'role') run('role', () => api.users.changeRole(u.id, other), `${u.username} is now ${ROLE_LABEL[other].toLowerCase()}`).then(() => users.reload());
              if (action === 'password') setResetting(u);
              if (action === 'remove') setRemoving(u);
            }}
          />
        );
      },
    },
  ];

  return (
    <Card title="Users" headingLevel={2}
      subtitle="People who can sign in to Shipyard. Role changes and removals take effect on the person's next request."
      headerActions={<Button variant="primary" size="sm" icon={<Icon name="add" />} onClick={() => setAdding(true)}>Add user</Button>}>
      <div className="sy-stack">
        <Table caption="Users" hideCaption columns={columns} data={users.data ?? []} getRowId={(u) => u.id} density="compact" responsive="stack"
          emptyState={users.loading ? 'Loading users…' : 'No users.'} />
        <dl className="sy-roles">
          {(Object.keys(ROLE_LABEL) as UserRole[]).map((r) => (
            <div key={r}><dt>{ROLE_LABEL[r]}</dt><dd>{ROLE_HELP[r]}</dd></div>
          ))}
        </dl>
      </div>

      <Dialog open={adding} onClose={closeAdd} title="Add user" size="sm"
        footer={<><Button onClick={closeAdd}>Cancel</Button><Button variant="primary" type="submit" form="add-user" loading={busy === 'add'}>Add user</Button></>}>
        <Form id="add-user" onSubmit={add} aria-label="Add user">
          <Input label="Username" required autoFocus value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="off"
            description="3–64 letters, digits, '.', '_' or '-'." />
          <PasswordInput label="Password" purpose="new" required value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="new-password"
            description="At least 10 characters. Share it with them; they can change it under Account." />
          <div>
            <SegmentedButton aria-label="Role" items={[{ value: 'DEVELOPER', label: 'Developer' }, { value: 'ADMINISTRATOR', label: 'Administrator' }]}
              value={[role]} onChange={(v) => v[0] && setRole(v[0] as UserRole)} />
            <p className="sy-help">{ROLE_HELP[role]}</p>
          </div>
        </Form>
      </Dialog>

      <Dialog open={!!resetting} onClose={() => { setResetting(null); setPassword(''); }} title={`New password for ${resetting?.username ?? ''}`} size="sm"
        footer={<><Button onClick={() => { setResetting(null); setPassword(''); }}>Cancel</Button><Button variant="primary" type="submit" form="reset-password" loading={busy === 'reset'}>Set password</Button></>}>
        <Form id="reset-password" onSubmit={resetPassword} aria-label="Set a new password">
          <PasswordInput label="New password" purpose="new" required autoFocus value={password} onChange={(e) => setPassword(e.target.value)}
            autoComplete="new-password" description="At least 10 characters. Their current sessions stay signed in." />
        </Form>
      </Dialog>

      <AlertDialog open={!!removing} tone="error" title={`Remove ${removing?.username}?`} confirmLabel="Remove"
        onCancel={() => setRemoving(null)}
        onConfirm={async () => {
          const target = removing;
          setRemoving(null);
          if (target) await run('remove', () => api.users.remove(target.id), `${target.username} removed`);
          users.reload();
        }}>
        They are signed out and can no longer sign in. Their applications, deployments and activity history are kept.
      </AlertDialog>
    </Card>
  );
}
