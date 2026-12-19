import { useCallback, useEffect, useState } from 'react';
import { AlertDialog, Button, Card, Input, MessageStrip, Text } from '@enterprise-ui/react';
import { api, errorMessage } from '../../services/api';
import { createPasskey, isPasskeySupported } from '../../services/passkeys';
import type { PasskeySummary } from '../../services/types';

function formatDate(value: string | null): string {
  if (!value) return 'Not used yet';
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? value : date.toLocaleString();
}

/** Add and remove discoverable WebAuthn credentials for the signed-in administrator. */
export function PasskeysCard() {
  const [passkeys, setPasskeys] = useState<PasskeySummary[]>([]);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [name, setName] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  const [removing, setRemoving] = useState<PasskeySummary | null>(null);
  const supported = isPasskeySupported();

  const loadPasskeys = useCallback(async () => {
    setLoading(true);
    try {
      setPasskeys(await api.auth.passkeys());
      setError(null);
    } catch (err) {
      setError(errorMessage(err));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => { void loadPasskeys(); }, [loadPasskeys]);

  const addPasskey = async () => {
    setError(null);
    setMessage(null);
    setBusy(true);
    try {
      const ceremony = await api.auth.passkeyRegistrationOptions();
      const credential = await createPasskey(ceremony);
      const label = name.trim() || 'My device';
      await api.auth.finishPasskeyRegistration(ceremony.challengeId, credential, label);
      setName('');
      setMessage('Passkey added. You can now use it from the sign-in screen.');
      await loadPasskeys();
    } catch (err) {
      setError(errorMessage(err));
    } finally {
      setBusy(false);
    }
  };

  const removePasskey = async () => {
    if (!removing) return;
    const target = removing;
    setRemoving(null);
    setError(null);
    setMessage(null);
    setBusy(true);
    try {
      await api.auth.deletePasskey(target.id);
      setMessage(`${target.name} was removed.`);
      await loadPasskeys();
    } catch (err) {
      setError(errorMessage(err));
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <Card title="Passkeys" subtitle="Use a device passkey or security key as an additional way to sign in.">
        <div className="sy-stack">
          <Text size="sm" tone="secondary">Password sign-in remains available. Passkeys are tied to this site and require user verification such as a fingerprint, face scan or device PIN.</Text>
          {error && <MessageStrip tone="error" title="Passkey action failed">{error}</MessageStrip>}
          {message && <MessageStrip tone="success">{message}</MessageStrip>}
          {!supported && <MessageStrip tone="warning" title="Passkeys are unavailable in this browser">Use a supported browser over HTTPS (or localhost) to add or sign in with passkeys.</MessageStrip>}

          <div style={{ display: 'flex', alignItems: 'end', gap: 'var(--eui-space-3)', flexWrap: 'wrap' }}>
            <div style={{ flex: '1 1 15rem' }}>
              <Input label="Passkey name" value={name} maxLength={80} onChange={(event) => setName(event.target.value)} placeholder="My laptop" />
            </div>
            <Button variant="primary" loading={busy} disabled={!supported || busy} onClick={addPasskey}>Add passkey</Button>
          </div>

          <div aria-live="polite" className="sy-stack">
            <Text as="strong" size="sm">Registered passkeys</Text>
            {loading ? <Text size="sm" tone="secondary">Loading passkeys…</Text> : passkeys.length === 0 ? (
              <Text size="sm" tone="secondary">No passkeys have been added to this account.</Text>
            ) : passkeys.map((passkey) => (
              <div key={passkey.id} style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 'var(--eui-space-3)', borderTop: '1px solid var(--eui-color-border-subtle)', paddingTop: 'var(--eui-space-3)' }}>
                <div>
                  <Text as="strong">{passkey.name}</Text>
                  <Text size="sm" tone="secondary">Added {formatDate(passkey.createdAt)} · {formatDate(passkey.lastUsedAt)}</Text>
                </div>
                <Button size="sm" variant="tertiary" disabled={busy} onClick={() => setRemoving(passkey)}>Remove</Button>
              </div>
            ))}
          </div>
        </div>
      </Card>

      <AlertDialog open={!!removing} tone="warning" title={`Remove ${removing?.name}?`} confirmLabel="Remove passkey"
        onCancel={() => setRemoving(null)} onConfirm={removePasskey}>
        This passkey will no longer be able to sign in to Shipyard. Password sign-in remains available.
      </AlertDialog>
    </>
  );
}
