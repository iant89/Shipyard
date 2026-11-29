import { useEffect, useRef, useState } from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import {
  AlertDialog, Badge, Button, Card, DescriptionList, Form, FormGroup, Icon, MessageStrip, Page, PasswordInput, SegmentedButton, Select, Text, THEMES,
  type IconId, type ThemePreference,
} from '@enterprise-ui/react';
import { api, errorMessage } from '../services/api';
import { useResource, type Resource } from '../hooks/useResource';
import { useAsyncAction } from '../hooks/useAsyncAction';
import { usePreferences } from '../state/preferences';
import { useSession } from '../state/session';
import type { SettingsView } from '../services/types';
import { appHref } from '../app/platformMode';
import { ShipyardUpdatesCard } from './settings/ShipyardUpdatesCard';
import { ApplicationDefaultsSection, DeploymentsSection } from './settings/PlatformSections';
import { NetworkingSection } from './settings/NetworkingSection';
import { ROLE_LABEL, UsersSection } from './settings/UsersSection';

interface Section {
  id: string;
  label: string;
  icon: IconId;
  group: 'Personal' | 'Platform' | 'System';
  adminOnly?: boolean;
}

const SECTIONS: Section[] = [
  { id: 'account', label: 'Account', icon: 'person-placeholder', group: 'Personal' },
  { id: 'appearance', label: 'Appearance', icon: 'palette', group: 'Personal' },
  { id: 'users', label: 'Users', icon: 'group', group: 'Platform', adminOnly: true },
  { id: 'applications', label: 'Application defaults', icon: 'product', group: 'Platform', adminOnly: true },
  { id: 'deployments', label: 'Deployments & limits', icon: 'process', group: 'Platform', adminOnly: true },
  { id: 'networking', label: 'Networking', icon: 'globe', group: 'Platform', adminOnly: true },
  { id: 'updates', label: 'Shipyard updates', icon: 'download', group: 'System', adminOnly: true },
  { id: 'maintenance', label: 'Maintenance', icon: 'wrench', group: 'System', adminOnly: true },
  { id: 'about', label: 'About this platform', icon: 'information', group: 'System' },
];

/**
 * Settings, one section per route (/settings/:section): personal settings
 * for everyone; platform settings, users, updates and maintenance for
 * administrators. Platform settings start from the SHIPYARD_* environment
 * variables and can be changed here at runtime.
 */
export function SettingsPage() {
  const { section = 'account' } = useParams();
  const navigate = useNavigate();
  const { status } = useSession();
  const isAdmin = (status?.role ?? 'ADMINISTRATOR') === 'ADMINISTRATOR';
  const settings = useResource(() => api.settings.get(), [], { stream: null, refreshOn: ['SettingsUpdated'] });
  const visible = SECTIONS.filter((s) => isAdmin || !s.adminOnly);
  const active = visible.find((s) => s.id === section) ?? visible[0];
  const go = (id: string) => navigate(`/settings/${id}`);
  // On narrow screens the sections are a horizontal strip: keep the current one in view.
  const navRef = useRef<HTMLElement>(null);
  useEffect(() => {
    navRef.current?.querySelector('[aria-current="page"]')?.scrollIntoView({ block: 'nearest', inline: 'center' });
  }, [active.id]);

  return (
    <Page title="Settings" subtitle={isAdmin ? 'Your account, and how this Shipyard platform runs' : 'Your account and preferences'}>
      <div className="sy-settings">
        <nav ref={navRef} className="sy-settings-nav" aria-label="Settings sections">
          {(['Personal', 'Platform', 'System'] as const).map((group) => {
            const items = visible.filter((s) => s.group === group);
            if (!items.length) return null;
            return (
              <div key={group} className="sy-settings-nav-group">
                <span className="sy-settings-nav-title">{group}</span>
                <ul>
                  {items.map((s) => (
                    <li key={s.id}>
                      <a href={appHref(`/settings/${s.id}`)} aria-current={s.id === active.id ? 'page' : undefined}
                        onClick={(e) => { e.preventDefault(); go(s.id); }}>
                        <Icon name={s.icon} />
                        <span>{s.label}</span>
                      </a>
                    </li>
                  ))}
                </ul>
              </div>
            );
          })}
        </nav>
        <div className="sy-settings-content">
          {settings.error && isAdmin && active.group === 'Platform' && (
            <MessageStrip tone="error" title="Could not load settings">{settings.error}</MessageStrip>
          )}
          {active.id === 'account' && <AccountSection />}
          {active.id === 'appearance' && <AppearanceSection />}
          {active.id === 'users' && <UsersSection />}
          {active.id === 'applications' && <ApplicationDefaultsSection settings={settings} />}
          {active.id === 'deployments' && <DeploymentsSection settings={settings} />}
          {active.id === 'networking' && <NetworkingSection settings={settings} />}
          {active.id === 'updates' && <ShipyardUpdatesCard />}
          {active.id === 'maintenance' && <MaintenanceSection />}
          {active.id === 'about' && <AboutSection settings={settings} />}
        </div>
      </div>
    </Page>
  );
}

function AccountSection() {
  const { status } = useSession();
  const { busy, run } = useAsyncAction();
  const [current, setCurrent] = useState('');
  const [next, setNext] = useState('');
  const role = status?.role ?? 'ADMINISTRATOR';

  const changePassword = async (e: React.FormEvent) => {
    e.preventDefault();
    const ok = await run('pw', () => api.auth.changePassword(current, next).then(() => true), 'Password changed');
    if (ok) {
      setCurrent('');
      setNext('');
    }
  };

  return (
    <Card title="Account" headingLevel={2} subtitle="Who you are signed in as, and your password.">
      <div className="sy-stack">
        <DescriptionList columns={2} items={[
          { term: 'User', description: status?.username ?? '–' },
          { term: 'Role', description: <Badge tone={role === 'ADMINISTRATOR' ? 'success' : 'neutral'}>{ROLE_LABEL[role]}</Badge> },
        ]} />
        <Form onSubmit={changePassword} aria-label="Change password">
          <FormGroup title="Change password" columns={2}>
            <PasswordInput label="Current password" purpose="current" autoComplete="current-password" value={current} onChange={(e) => setCurrent(e.target.value)} required />
            <PasswordInput label="New password" purpose="new" autoComplete="new-password" value={next} onChange={(e) => setNext(e.target.value)} required description="At least 10 characters." />
          </FormGroup>
          <div><Button type="submit" loading={busy === 'pw'}>Change password</Button></div>
        </Form>
      </div>
    </Card>
  );
}

function AppearanceSection() {
  const { theme, density, setTheme, setDensity } = usePreferences();
  const themeOptions = [
    { value: 'system', label: 'System' },
    { value: 'light', label: 'Light' },
    { value: 'dark', label: 'Dark' },
    { value: 'high-contrast', label: 'High contrast' },
    ...THEMES.filter((t) => !['light', 'dark', 'high-contrast'].includes(t.name)).map((t) => ({ value: t.name, label: t.label })),
  ];
  return (
    <Card title="Appearance" headingLevel={2} subtitle="Saved in this browser only.">
      <FormGroup columns={2}>
        <Select label="Theme" value={theme} options={themeOptions} onChange={(v) => v && setTheme(v as ThemePreference)}
          description="System follows your operating system's light or dark preference." />
        <div>
          <SegmentedButton
            aria-label="Density"
            items={[{ value: 'compact', label: 'Compact' }, { value: 'cozy', label: 'Cozy' }]}
            value={[density]}
            onChange={(v) => v[0] && setDensity(v[0] as 'compact' | 'cozy')}
          />
          <p className="sy-help">Compact suits dashboards and tables; cozy gives forms more room and larger touch targets.</p>
        </div>
      </FormGroup>
    </Card>
  );
}

function MaintenanceSection() {
  const [confirmClearCache, setConfirmClearCache] = useState(false);
  const [cacheResult, setCacheResult] = useState<
    { status: 'clearing' | 'cleared' } | { status: 'failed'; detail: string } | null
  >(null);
  const clearingCache = cacheResult?.status === 'clearing';

  const clearBuildCache = async () => {
    setConfirmClearCache(false);
    setCacheResult({ status: 'clearing' });
    try {
      await api.platform.clearBuildCache();
      setCacheResult({ status: 'cleared' });
    } catch (error) {
      setCacheResult({ status: 'failed', detail: errorMessage(error) });
    }
  };

  return (
    <Card title="Maintenance" headingLevel={2} subtitle="Housekeeping for this host. Old deployments are cleaned up automatically every night at 03:17.">
      <div className="sy-stack">
        <FormGroup title="Docker build cache" description="Layers Docker keeps to speed up builds. Clearing it frees disk space; the next builds take longer.">
          <div>
            <Button variant="destructive" loading={clearingCache} disabled={clearingCache} onClick={() => setConfirmClearCache(true)}>
              {clearingCache ? 'Clearing build cache…' : 'Clear build cache'}
            </Button>
          </div>
        </FormGroup>
        {cacheResult?.status === 'cleared' && (
          <MessageStrip tone="success" announce="polite" title="Docker build cache cleared">
            Unused build cache was pruned from the shared Docker builder.
          </MessageStrip>
        )}
        {cacheResult?.status === 'failed' && (
          <MessageStrip tone="error" announce="assertive" title="Could not clear Docker build cache">
            {cacheResult.detail}
          </MessageStrip>
        )}
      </div>
      <AlertDialog open={confirmClearCache} tone="warning" title="Clear build cache?" confirmLabel="Clear build cache"
        onCancel={() => setConfirmClearCache(false)} onConfirm={clearBuildCache}>
        This removes unused Docker build cache for the entire host, including builds outside Shipyard.
        Future builds may take longer. Running applications, images, and volumes are not deleted.
      </AlertDialog>
    </Card>
  );
}

function AboutSection({ settings }: { settings: Resource<SettingsView> }) {
  const info = useResource(() => api.platform.info(), []);
  const i = info.data;
  const env = settings.data?.environment;
  const envVar = (name: string) => <code className="sy-mono">{name}</code>;
  return (
    <div className="sy-stack">
      <Card title="About this platform" headingLevel={2}>
        <DescriptionList columns={2} items={[
          { term: 'Version', description: i?.version ?? '–' },
          { term: 'Docker', description: i ? (i.dockerAvailable ? `Available · ${i.dockerVersion}` : 'Not available') : '–' },
          { term: 'Public URL', description: i?.publicUrl ?? '–' },
          { term: 'Webhook base', description: i ? <code className="sy-mono">{i.publicUrl}/api/webhooks/github/…</code> : '–' },
          { term: 'Database', description: 'SQLite' },
          { term: 'Data directory', description: i ? <code className="sy-mono">{i.dataDir}</code> : '–' },
        ]} />
      </Card>
      <Card title="Set by the environment" headingLevel={2}
        subtitle="Docker Compose uses these when it starts the containers, so they change only in the environment (.env) followed by a restart.">
        <div className="sy-stack">
          <DescriptionList columns={2} items={[
            { term: <>HTTPS · {envVar('SHIPYARD_HTTPS')}</>, description: env ? (env.https ? 'On' : 'Off') : '–' },
            { term: <>Public URL · {envVar('SHIPYARD_PUBLIC_URL')}</>, description: env?.publicUrl ?? '–' },
            { term: <>Data directory · {envVar('SHIPYARD_DATA_DIR')}</>, description: env ? <code className="sy-mono">{env.dataDir}</code> : '–' },
            { term: <>Docker network · {envVar('SHIPYARD_DOCKER_NETWORK')}</>, description: env ? `${env.dockerNetwork}${env.dockerSubnet ? ` · ${env.dockerSubnet}` : ''}` : '–' },
            { term: <>Caddy admin API · {envVar('SHIPYARD_CADDY_ADMIN_URL')}</>, description: env?.caddyAdminUrl ? <code className="sy-mono">{env.caddyAdminUrl}</code> : 'Not set' },
            { term: <>HTTP port · {envVar('SHIPYARD_HTTP_PORT')}</>, description: env?.httpPort ?? (i?.httpPort ? `${i.httpPort} (detected)` : 'Detected') },
          ]} />
          <Text tone="secondary" size="sm">
            Back up the data directory (the database and <code className="sy-mono">database/secret.key</code>) to keep applications, secrets, settings and webhooks.
          </Text>
        </div>
      </Card>
    </div>
  );
}
