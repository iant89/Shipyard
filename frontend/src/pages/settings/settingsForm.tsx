import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { Badge, Button, Card, Icon, Text } from '@enterprise-ui/react';
import { api } from '../../services/api';
import { useAsyncAction } from '../../hooks/useAsyncAction';
import type { Resource } from '../../hooks/useResource';
import type { PlatformSettings, SettingKey, SettingsView } from '../../services/types';

/** Environment variables that provide a setting's default (the rest default to a built-in value). */
export const ENV_VARS: Partial<Record<SettingKey, string>> = {
  baseDomain: 'SHIPYARD_BASE_DOMAIN',
  platformDomain: 'SHIPYARD_PLATFORM_DOMAIN',
  acmeEmail: 'SHIPYARD_ACME_EMAIL',
  mdns: 'SHIPYARD_MDNS',
  concurrentDeployments: 'SHIPYARD_WORKER_THREADS',
  retainDeployments: 'SHIPYARD_RETAIN_DEPLOYMENTS',
  crashRestartThreshold: 'SHIPYARD_CRASH_RESTART_THRESHOLD',
  allowLocalRepositories: 'SHIPYARD_ALLOW_LOCAL_REPOSITORIES',
};

type Draft<K extends SettingKey> = Pick<PlatformSettings, K>;

export interface SettingsForm<K extends SettingKey> {
  draft: Draft<K> | null;
  view: SettingsView | undefined;
  set: <F extends K>(key: F, value: PlatformSettings[F]) => void;
  /** Keys whose draft differs from the saved value. */
  dirty: K[];
  /** Keys saved from the UI, i.e. not following the environment default. */
  custom: K[];
  saving: boolean;
  save: () => Promise<boolean>;
  discard: () => void;
  resetToDefaults: () => Promise<void>;
  /** Field description: what the setting does plus its default. */
  hint: (key: K, text: ReactNode, format?: (v: PlatformSettings[K]) => string) => ReactNode;
  /** Field label, marked when the value is saved here rather than following the environment. */
  label: (key: K, text: string) => ReactNode;
}

/**
 * Draft state for one settings section: edits stay local until saved, only
 * changed keys are sent, and "Reset to defaults" clears the section's saved
 * values so they follow the environment again.
 */
export function useSettingsForm<K extends SettingKey>(settings: Resource<SettingsView>, keys: readonly K[]): SettingsForm<K> {
  const { busy, run } = useAsyncAction();
  const view = settings.data;
  const [draft, setDraft] = useState<Draft<K> | null>(null);
  const pick = (v: PlatformSettings) => Object.fromEntries(keys.map((k) => [k, v[k]])) as Draft<K>;

  // Take the saved values when they load or change, unless the user is mid-edit.
  const savedKey = view ? JSON.stringify(pick(view.values)) : '';
  const dirty = useMemo(
    () => (draft && view ? keys.filter((k) => draft[k] !== view.values[k]) : []),
    [draft, view, keys],
  );
  useEffect(() => {
    if (view && dirty.length === 0) setDraft(pick(view.values));
  }, [savedKey]); // eslint-disable-line react-hooks/exhaustive-deps

  const custom = view ? keys.filter((k) => view.overridden.includes(k)) : [];

  const save = async () => {
    if (!draft || !dirty.length) return true;
    const changes = Object.fromEntries(dirty.map((k) => [k, draft[k]]));
    const r = await run('save', () => api.settings.update(changes), 'Settings saved');
    if (!r) return false;
    settings.setData(r);
    setDraft(pick(r.values));
    return true;
  };

  return {
    draft,
    view,
    dirty,
    custom,
    saving: busy === 'save' || busy === 'reset',
    set: (key, value) => setDraft((d) => (d ? { ...d, [key]: value } : d)),
    save,
    discard: () => view && setDraft(pick(view.values)),
    resetToDefaults: async () => {
      const changes = Object.fromEntries(custom.map((k) => [k, null]));
      const r = await run('reset', () => api.settings.update(changes), 'Defaults restored');
      if (r) {
        settings.setData(r);
        setDraft(pick(r.values));
      }
    },
    hint: (key, text, format) => {
      if (!view) return text;
      const d = view.defaults[key];
      const shown = format ? format(d) : typeof d === 'boolean' ? (d ? 'on' : 'off') : d === '' ? 'none' : String(d);
      const env = ENV_VARS[key];
      return <>{text} <span className="sy-default">Default: {shown}{env && <> · <code className="sy-mono">{env}</code></>}</span></>;
    },
    label: (key, text) => (
      <span className="sy-row" style={{ gap: 'var(--eui-space-1)' }}>
        {text}
        {view?.overridden.includes(key) && <Badge tone="information">Set here</Badge>}
      </span>
    ),
  };
}

/**
 * A settings section: a card with title and description, the fields, and a
 * footer that shows unsaved changes with Save and Discard.
 */
export function SettingsSection<K extends SettingKey>({ title, description, form, children, onSave, extra }: {
  title: string;
  description: ReactNode;
  form?: SettingsForm<K>;
  children: ReactNode;
  /** Replaces the default save (e.g. to review the Caddy change first). */
  onSave?: () => void;
  extra?: ReactNode;
}) {
  const dirty = form?.dirty.length ?? 0;
  return (
    <Card
      title={title}
      subtitle={description}
      headingLevel={2}
      headerActions={form && form.custom.length > 0 ? (
        <Button size="sm" variant="tertiary" icon={<Icon name="undo" />} loading={form.saving && dirty === 0} onClick={form.resetToDefaults}>
          Reset to defaults
        </Button>
      ) : undefined}
      footer={form ? (
        <div className="sy-settings-footer" data-dirty={dirty > 0}>
          <Text tone="secondary" size="sm" aria-live="polite">
            {dirty > 0 ? `${dirty} unsaved ${dirty === 1 ? 'change' : 'changes'}` : form.custom.length ? `${form.custom.length} set here · the rest follow the environment` : 'All values follow the environment defaults'}
          </Text>
          <span className="sy-row">
            <Button disabled={!dirty || form.saving} onClick={form.discard}>Discard</Button>
            <Button variant="primary" disabled={!dirty} loading={form.saving && dirty > 0} onClick={onSave ?? (() => void form.save())}>Save changes</Button>
          </span>
        </div>
      ) : undefined}
    >
      {form && !form.draft ? <Text tone="secondary">Loading settings…</Text> : children}
      {extra}
    </Card>
  );
}
