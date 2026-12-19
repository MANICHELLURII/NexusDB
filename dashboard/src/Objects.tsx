import { useEffect, useState, type FormEvent } from 'react';
import { ArrowLeft, ArrowRight, Download, File as FileIcon, GitCompare, GitFork, History, Plus, RefreshCw, Search, Upload } from 'lucide-react';
import { ApiError, bytes, errorText, headTag, json, listPath, objectsPath, post, request, time,
  type Diff, type Page, type StoredObject, type Version } from './api';

type Props = { token: string; onExpired: () => void };

function report(failure: unknown, setError: (value: string) => void, onExpired: Props['onExpired']) {
  if (failure instanceof ApiError && failure.status === 401) onExpired();
  else setError(errorText(failure));
}

function Pager({ page, more, move }: { page: number; more?: boolean; move: (page: number) => void }) {
  return <div className="pager"><button aria-label="Previous page" disabled={page === 0} onClick={() => move(page - 1)}><ArrowLeft size={15} /></button>
    <span>Page {page + 1}</span><button aria-label="Next page" disabled={!more} onClick={() => move(page + 1)}><ArrowRight size={15} /></button></div>;
}

export function ObjectBrowser({ token, onExpired }: Props) {
  const [query, setQuery] = useState('');
  const [draft, setDraft] = useState('');
  const [page, setPage] = useState(0);
  const [rows, setRows] = useState<Page<StoredObject>>();
  const [selection, setSelection] = useState<StoredObject>();
  const [creating, setCreating] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);
  const refresh = () => setRevision(value => value + 1);
  useEffect(() => {
    const controller = new AbortController();
    json<Page<StoredObject>>(listPath(page, query), token, { signal: controller.signal }).then(setRows)
      .catch(failure => { if (!controller.signal.aborted) report(failure, setError, onExpired); });
    return () => controller.abort();
  }, [token, query, page, revision]);

  async function create(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setBusy(true); setError('');
    const name = new FormData(event.currentTarget).get('name');
    try {
      const object = await json<StoredObject>(objectsPath, token, post({ name }));
      setCreating(false); setPage(0); setDraft(''); setQuery(''); setSelection(object); refresh();
    } catch (failure) { report(failure, setError, onExpired); }
    finally { setBusy(false); }
  }

  return <>
    <div className="heading"><div><h1>Objects</h1><p>Browse stored files and manage their versions.</p></div>
      <button className="primary" onClick={() => setCreating(value => !value)} aria-expanded={creating}><Plus size={18} /> New object</button>
    </div>
    {error && <p role="alert" className="error">{error}</p>}
    {creating && <form className="panel inline editor" onSubmit={create}>
      <label>Object name<input name="name" required maxLength={64} pattern="[a-z0-9][a-z0-9_\-]{0,63}" placeholder="release-artifact" autoFocus /></label>
      <button className="primary" disabled={busy}>Create object</button><button type="button" onClick={() => setCreating(false)}>Cancel</button>
    </form>}
    <div className="workspace">
      <section className="panel browse" aria-label="Object list">
        <div className="panelHead"><h2>Object browser</h2><button className="iconButton" title="Reload objects" onClick={refresh}><RefreshCw size={17} /></button></div>
        <form className="search" onSubmit={event => { event.preventDefault(); setError(''); setPage(0); setQuery(draft.trim().toLowerCase()); }}>
          <Search size={17} /><input aria-label="Search by name" placeholder="Search by name" value={draft} maxLength={64}
            onChange={event => { setDraft(event.target.value); if (!event.target.value) { setQuery(''); setPage(0); } }} />
          <button>Search</button>
        </form>
        <div className="listLabel"><span>Name</span><span>Head</span></div>
        {!rows && !error && <p className="empty" role="status">Loading objects…</p>}
        {rows?.items.length === 0 && <div className="empty"><FileIcon size={28} /><strong>{query ? 'No matching objects' : 'No objects yet'}</strong>
          <span>{query ? 'Try a different name.' : 'Create an object to upload its first version.'}</span></div>}
        {rows?.items.map(object => <button key={object.id} className="objectRow" aria-pressed={selection?.id === object.id}
          onClick={() => setSelection(object)}>
          <span className="fileIcon"><FileIcon size={18} /></span><span><strong>{object.name}</strong><small>{time(object.createdAt)}</small></span>
          <span className="mono mini">{object.headVersionId?.slice(0, 8) ?? 'Empty'}</span>
        </button>)}
        <Pager page={page} more={rows?.hasMore} move={next => { setRows(undefined); setPage(next); }} />
      </section>
      {selection ? <ObjectDetail key={selection.id} object={selection} token={token} onExpired={onExpired} onChange={refresh} />
        : <section className="panel detail blank"><div className="detailIcon"><GitFork size={30} /></div><h2>Object details</h2>
          <p>Select an object to view its history, upload a new version or compare revisions.</p></section>}
    </div>
  </>;
}

function ObjectDetail({ token, onExpired, object, onChange }: Props & { object: StoredObject; onChange: () => void }) {
  const path = `${objectsPath}/${object.id}`;
  const [current, setCurrent] = useState(object);
  const [page, setPage] = useState(0);
  const [history, setHistory] = useState<Page<Version>>();
  const [revision, setRevision] = useState(0);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [mode, setMode] = useState<'history' | 'upload' | 'compare'>('history');
  const [comparison, setComparison] = useState<Diff>();
  const [rollback, setRollback] = useState<Version>();
  function reload() { setRevision(value => value + 1); }

  useEffect(() => {
    const controller = new AbortController();
    Promise.all([
      json<StoredObject>(path, token, { signal: controller.signal }),
      json<Page<Version>>(`${path}/versions?page=${page}&size=10`, token, { signal: controller.signal }),
    ]).then(([metadata, versions]) => { setCurrent(metadata); setHistory(versions); })
      .catch(failure => { if (!controller.signal.aborted) report(failure, setError, onExpired); });
    return () => controller.abort();
  }, [path, token, page, revision]);

  async function action(operation: () => Promise<void>) {
    setError(''); setNotice(''); setBusy(true);
    try { await operation(); }
    catch (failure) { report(failure, setError, onExpired); }
    finally { setBusy(false); }
  }

  async function publish(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    const file = data.get('file');
    if (!file || typeof file === 'string' || !file.name) return;
    const message = String(data.get('message') ?? '');
    if (/[^\x20-\x7e]/.test(file.name + message)) { setError('Use printable ASCII in the filename and message.'); return; }
    await action(async () => {
      await request(path + '/versions', token, {
        method: 'POST', body: file, headers: { 'Content-Type': 'application/octet-stream',
          'If-Match': headTag(current.headVersionId), 'X-Filename': file.name, 'X-Commit-Message': message },
      });
      changed('Version uploaded.');
    });
  }

  function changed(message: string) {
    setMode('history'); setRollback(undefined); setPage(0); reload(); onChange(); setNotice(message);
  }

  function restore(version: Version) {
    void action(async () => {
      await json(path + '/rollback', token, post({ versionId: version.id }, { 'If-Match': headTag(current.headVersionId) }));
      changed(`Restored revision ${version.generation} as a new version.`);
    });
  }

  function download(version: Version) {
    void action(async () => {
      const response = await request(`${path}/versions/${version.id}/content`, token);
      const url = URL.createObjectURL(await response.blob());
      const anchor = document.createElement('a');
      anchor.href = url; anchor.download = version.filename;
      document.body.append(anchor); anchor.click(); anchor.remove();
      window.setTimeout(() => URL.revokeObjectURL(url), 1000);
    });
  }

  function compare(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const values = new FormData(event.currentTarget);
    setComparison(undefined);
    void action(async () => setComparison(await json<Diff>(
      `${path}/diff?${new URLSearchParams({ before: String(values.get('before')), after: String(values.get('after')) })}`, token,
    )));
  }

  return <section className="panel detail" aria-label="Object details">
    <div className="panelHead"><div><h2>{object.name}</h2><span className="mono muted mini">{object.id}</span></div>
      <button className="iconButton" title="Reload object and head" disabled={busy} onClick={() => { setError(''); reload(); }}><RefreshCw size={17} /></button></div>
    <div className="tabs" aria-label="Object views">
      <button aria-pressed={mode === 'history'} onClick={() => setMode('history')}><History size={16} /> History</button>
      <button aria-pressed={mode === 'upload'} onClick={() => setMode('upload')}><Upload size={16} /> Upload</button>
      <button aria-pressed={mode === 'compare'} onClick={() => setMode('compare')}><GitCompare size={16} /> Compare</button>
    </div>
    {error && <p role="alert" className="error">{error}</p>}
    {notice && <p role="status" className="notice">{notice}</p>}
    {mode === 'history' && <>
      {rollback && <div className="confirmation"><p>Restore revision {rollback.generation} as a new head?</p>
        <button className="primary" disabled={busy} onClick={() => restore(rollback)}>Confirm rollback</button>
        <button onClick={() => setRollback(undefined)}>Cancel</button>
      </div>}
      {!history && !error && <p className="empty" role="status">Loading history…</p>}
      {history?.items.length === 0 && <p className="empty">Upload a file to create the first version.</p>}
      {history?.items.map(version => <article key={version.id} className="version">
        <div><div className="versionTitle"><strong>Revision {version.generation}</strong>
          {version.id === current.headVersionId && <span className="pill">Head</span>}</div>
          <p>{version.filename} <span>·</span> {bytes(version.size)}</p>
          {version.message && <p>{version.message}</p>}
          <small>{time(version.createdAt)} <span>·</span> <code title={version.id}>{version.id.slice(0, 8)}</code></small>
        </div>
        <div className="versionActions"><button disabled={busy} onClick={() => download(version)} aria-label={`Download revision ${version.generation}`}><Download size={16} /> Download</button>
          {version.id !== current.headVersionId && <button disabled={busy} onClick={() => setRollback(version)}>Rollback</button>}</div>
      </article>)}
      <Pager page={page} more={history?.hasMore} move={setPage} />
    </>}
    {mode === 'upload' && <form className="editor" onSubmit={publish}>
      <label>File<input type="file" name="file" required /></label>
      <label>Version message<input name="message" maxLength={4000} placeholder="Describe the change" /></label>
      <button className="primary" disabled={busy || !history}><Upload size={16} /> {busy ? 'Uploading…' : 'Upload version'}</button>
    </form>}
    {mode === 'compare' && <div className="editor">
      <form onSubmit={compare}>
        <label>Before version ID<input name="before" list="version-ids" required defaultValue={history?.items[1]?.id} /></label>
        <label>After version ID<input name="after" list="version-ids" required defaultValue={current.headVersionId ?? ''} /></label>
        <datalist id="version-ids">{history?.items.map(version => <option key={version.id} value={version.id}>Revision {version.generation}</option>)}</datalist>
        <button className="primary" disabled={busy}>Compare versions</button>
      </form>
      {comparison && <div aria-label="Comparison result">
        <div className="diff">{(['added', 'removed', 'changed', 'reused'] as const).map(kind =>
          <div key={kind}><strong>{comparison[kind]}</strong><span>{kind}</span></div>)}</div>
        <details><summary>Chunk positions</summary><ol>{comparison.positions.slice(0, 200).map(item =>
          <li key={item.index}>Position {item.index + 1} · {item.kind.toLowerCase()}</li>)}</ol>
          {comparison.positions.length > 200 && <p>Showing the first 200 positions.</p>}</details>
      </div>}
    </div>}
  </section>;
}
