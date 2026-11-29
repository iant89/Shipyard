import { useEffect, useMemo, useState } from 'react';
import { Badge, Button, Card, Dialog, EmptyState, Form, Icon, Input, MessageStrip, TextArea } from '@enterprise-ui/react';
import { api, errorMessage } from '../../services/api';
import { useAsyncAction } from '../../hooks/useAsyncAction';
import type { BuildFileView, BuildFilesWorkspace } from '../../services/types';

const ROOT_FILES = new Set(['Dockerfile', '.dockerignore', 'platform.yml', 'platform.yaml', '.platform.yml', 'Procfile', 'package.json']);
const STARTER_PATHS = ['Dockerfile', 'platform.yml', 'Procfile', 'package.json', '.dockerignore', 'entrypoint.sh', 'start.sh'];

const preferredFile = (files: BuildFileView[]) => {
  for (const name of ['Dockerfile', 'platform.yml', '.platform.yml', 'platform.yaml', 'Procfile', 'package.json']) {
    const found = files.find((f) => f.path === name && f.editable);
    if (found) return found.path;
  }
  return files.find((f) => f.editable)?.path ?? files[0]?.path ?? null;
};

function supportedPath(path: string): boolean {
  if (!path || path.length > 512 || path.startsWith('/') || path.includes('\\') || path.includes(':')) return false;
  const segments = path.split('/');
  if (segments.some((part) => !part || part === '.' || part === '..' || part.length > 255
    || part.toLowerCase() === '.git' || part.toLowerCase() === '.shipyard' || /[\u0000-\u001f\u007f]/.test(part))) return false;
  if (ROOT_FILES.has(path)) return true;
  return (path.endsWith('/package.json') && segments.length <= 6) || (path.endsWith('.sh') && segments.length <= 8);
}

/** A focused editor for Docker and other build / boot files; it is not a general source-code editor. */
export function BuildFilesTab({ applicationId }: { applicationId: string }) {
  const [workspace, setWorkspace] = useState<BuildFilesWorkspace | null>(null);
  const [drafts, setDrafts] = useState<Record<string, string>>({});
  const [pending, setPending] = useState<string[]>([]);
  const [selectedPath, setSelectedPath] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const [selectionError, setSelectionError] = useState<string | null>(null);
  const [addOpen, setAddOpen] = useState(false);
  const [newPath, setNewPath] = useState('Dockerfile');
  const [addError, setAddError] = useState<string | null>(null);
  const { busy, run } = useAsyncAction();

  useEffect(() => {
    let current = true;
    setLoading(true);
    setLoadError(null);
    api.applications.buildFiles(applicationId)
      .then((data) => {
        if (!current) return;
        setWorkspace(data);
        setDrafts(Object.fromEntries(data.files.map((f) => [f.path, f.content])));
        setPending([]);
        setSelectedPath((path) => path && data.files.some((f) => f.path === path) ? path : preferredFile(data.files));
        setSelectionError(null);
      })
      .catch((error: unknown) => {
        if (current) setLoadError(errorMessage(error));
      })
      .finally(() => {
        if (current) setLoading(false);
      });
    return () => { current = false; };
  }, [applicationId, reloadKey]);

  const file = workspace?.files.find((entry) => entry.path === selectedPath) ?? null;
  const draft = selectedPath == null ? '' : drafts[selectedPath] ?? file?.content ?? '';
  const isPending = selectedPath != null && pending.includes(selectedPath);
  const dirty = !!file && (isPending || draft !== file.content);
  const orderedFiles = useMemo(() => workspace?.files ?? [], [workspace?.files]);

  const selectFile = (path: string) => {
    if (dirty) {
      setSelectionError('Save or discard the current file changes before switching files.');
      return;
    }
    setSelectionError(null);
    setSelectedPath(path);
  };

  const save = async () => {
    if (!file || !selectedPath || !dirty || !file.editable) return;
    const content = draft;
    const result = await run('save-file', () => api.applications.saveBuildFile(applicationId, selectedPath, content),
      `${selectedPath} saved for future deployments.`);
    if (!result) return;
    setWorkspace((current) => current && ({
      ...current,
      files: current.files.map((entry) => entry.path === selectedPath
        ? { ...entry, content, overridden: true, editable: true, updatedAt: result.updatedAt, message: null }
        : entry),
    }));
    setDrafts((current) => ({ ...current, [selectedPath]: content }));
    setPending((current) => current.filter((path) => path !== selectedPath));
    setSelectionError(null);
  };

  const reset = async () => {
    if (!file || !selectedPath || !file.overridden || dirty) return;
    const path = selectedPath;
    const result = await run('reset-file', async () => {
      await api.applications.resetBuildFile(applicationId, path);
      return true;
    }, `${path} will use the configured Git branch again.`);
    if (result) setReloadKey((key) => key + 1);
  };

  const discardNewFile = () => {
    if (!selectedPath || !isPending) return;
    const path = selectedPath;
    setWorkspace((current) => current && ({ ...current, files: current.files.filter((entry) => entry.path !== path) }));
    setDrafts((current) => {
      const next = { ...current };
      delete next[path];
      return next;
    });
    setPending((current) => current.filter((entry) => entry !== path));
    setSelectedPath((current) => current === path ? preferredFile((workspace?.files ?? []).filter((entry) => entry.path !== path)) : current);
  };

  const addFile = (event: React.FormEvent) => {
    event.preventDefault();
    const path = newPath.trim();
    if (!supportedPath(path)) {
      setAddError('Use Dockerfile, .dockerignore, platform.yml, Procfile, package.json, or a relative .sh startup script path.');
      return;
    }
    if (workspace?.files.some((entry) => entry.path === path)) {
      setAddError('That file is already listed. Select it from the file list instead.');
      return;
    }
    const entry: BuildFileView = {
      path, content: '', inRepository: false, overridden: false, editable: true, updatedAt: null, message: null,
    };
    setWorkspace((current) => current && ({ ...current, files: [...current.files, entry] }));
    setDrafts((current) => ({ ...current, [path]: '' }));
    setPending((current) => [...current, path]);
    setSelectedPath(path);
    setSelectionError(null);
    setAddError(null);
    setAddOpen(false);
  };

  const retry = () => setReloadKey((key) => key + 1);

  return (
    <div className="sy-stack">
      <MessageStrip tone="information" title="Shipyard-local build file overrides">
        Edits are applied to the checked-out commit during future deployments. They are not committed or pushed to Git and stay active until you reset them.
        Supported files: Dockerfile, .dockerignore, platform.yml, Procfile, package.json, and .sh scripts (often referenced by a start command or Dockerfile; 256 KiB per file).
        Settings overrides are used by generated runtimes; Dockerfile builds start from the Dockerfile's CMD/ENTRYPOINT.
      </MessageStrip>

      {loadError && (
        <MessageStrip tone="error" title="Could not load build files" actions={<Button size="sm" onClick={retry}>Retry</Button>}>
          {loadError}
        </MessageStrip>
      )}

      {workspace && (
        <Card title="Build and startup files"
          subtitle={`Branch ${workspace.branch} · ${workspace.rootDirectory === '.' ? 'repository root' : workspace.rootDirectory} · source ${workspace.commitSha.slice(0, 12)}`}
          headerActions={<Button size="sm" icon={<Icon name="add" />} onClick={() => { setNewPath(STARTER_PATHS.find((p) => !workspace.files.some((f) => f.path === p)) ?? 'scripts/start.sh'); setAddError(null); setAddOpen(true); }} disabled={loading || !!loadError || dirty}>Add file</Button>}>
          {loading ? (
            <div className="sy-build-files-loading" role="status">Loading repository build files…</div>
          ) : orderedFiles.length === 0 ? (
            <EmptyState icon="document-text" title="No build files found" description="Add a Dockerfile, platform.yml, or a startup script to customize how Shipyard builds and starts this application."
              actions={<Button variant="primary" icon={<Icon name="add" />} onClick={() => { setNewPath('Dockerfile'); setAddError(null); setAddOpen(true); }}>Add a file</Button>} />
          ) : (
            <div className="sy-build-editor">
              <nav className="sy-build-file-list" aria-label="Build files">
                {orderedFiles.map((entry) => {
                  const isSelected = selectedPath === entry.path;
                  const unsaved = pending.includes(entry.path) || drafts[entry.path] !== entry.content;
                  return (
                    <button key={entry.path} type="button" className="sy-build-file-item" data-selected={isSelected}
                      aria-pressed={isSelected} disabled={!entry.editable} onClick={() => selectFile(entry.path)} title={entry.message ?? entry.path}>
                      <span className="sy-build-file-name">{entry.path}</span>
                      <span className="sy-build-file-tags">
                        {unsaved ? <Badge tone="information">Unsaved</Badge> : entry.overridden ? <Badge tone="warning">Local</Badge> : <Badge>{entry.inRepository ? 'Git' : 'New'}</Badge>}
                      </span>
                    </button>
                  );
                })}
              </nav>

              <section className="sy-build-file-editor" aria-label={file ? `Edit ${file.path}` : 'Build file editor'}>
                {file ? (
                  <>
                    <div className="sy-build-file-toolbar">
                      <div className="sy-build-file-heading">
                        <code className="sy-mono">{file.path}</code>
                        {file.overridden && !isPending && <Badge tone="warning">Shipyard override</Badge>}
                        {isPending && <Badge tone="information">New file · not saved</Badge>}
                      </div>
                      <div className="sy-row">
                        {isPending ? (
                          <Button size="sm" variant="tertiary" onClick={discardNewFile} disabled={busy === 'save-file'}>Discard draft</Button>
                        ) : file.overridden ? (
                          <Button size="sm" variant="tertiary" onClick={reset} disabled={busy === 'reset-file' || dirty}>Reset to Git</Button>
                        ) : null}
                        <Button size="sm" variant="primary" onClick={save} loading={busy === 'save-file'} disabled={!dirty || !file.editable || busy === 'reset-file'}>
                          Save file
                        </Button>
                      </div>
                    </div>
                    {file.message && <MessageStrip tone="warning">{file.message}</MessageStrip>}
                    {selectionError && <MessageStrip tone="warning" title="Unsaved changes">{selectionError}</MessageStrip>}
                    <TextArea label={`${file.path} contents`} hideLabel rows={24} maxLength={262144} value={draft}
                      onChange={(event) => setDrafts((current) => ({ ...current, [file.path]: event.target.value }))}
                      disabled={!file.editable || busy === 'save-file'} className="sy-code-editor" spellCheck={false} autoCapitalize="off" autoCorrect="off" />
                    <div className="sy-build-file-footer">
                      <span>{file.inRepository ? 'Repository version is available' : 'This file does not exist in the repository yet'}</span>
                      <span>{new TextEncoder().encode(draft).length.toLocaleString()} bytes · max 262,144</span>
                    </div>
                  </>
                ) : (
                  <EmptyState size="sm" title="Select a file" description="Choose a build or startup file from the list." />
                )}
              </section>
            </div>
          )}
        </Card>
      )}

      <Dialog open={addOpen} onClose={() => setAddOpen(false)} title="Add build or startup file" size="sm"
        footer={<><Button onClick={() => setAddOpen(false)}>Cancel</Button><Button variant="primary" type="submit" form="build-file-add-form">Create draft</Button></>}>
        <Form id="build-file-add-form" onSubmit={addFile} aria-label="Add a build file">
          <Input label="File path" required value={newPath} onChange={(event) => setNewPath(event.target.value)} className="sy-mono"
            description="Relative to the configured application root. Example: scripts/start.sh" />
          {addError && <MessageStrip tone="error" title="Check the file path">{addError}</MessageStrip>}
          <MessageStrip tone="information">
            You can create Dockerfile, platform.yml, Procfile, package.json, .dockerignore, or a .sh startup script. The draft is not used until you save it.
          </MessageStrip>
        </Form>
      </Dialog>
    </div>
  );
}
