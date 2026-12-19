import { useEffect, useState, type FormEvent } from 'react';
import { Activity, Archive, ArrowRight, Box, Database, FolderOpen, LogOut, Moon, Sun } from 'lucide-react';
import { ApiError, errorText, json, post, type Session } from './api';
import { ObjectBrowser } from './Objects';
import { Operations } from './Operations';

export default function App() {
  const [session, setSession] = useState<Session>();
  const [operations, setOperations] = useState(false);
  const [view, setView] = useState<'objects' | 'operations'>('objects');
  const [dark, setDark] = useState(() => localStorage.getItem('nexus-theme') !== 'light');
  const [banner, setBanner] = useState('');
  useEffect(() => {
    document.documentElement.dataset.theme = dark ? 'dark' : 'light';
    localStorage.setItem('nexus-theme', dark ? 'dark' : 'light');
  }, [dark]);
  useEffect(() => {
    if (!session) return;
    const controller = new AbortController();
    json('/actuator/metrics', session.token, { signal: controller.signal })
      .then(() => setOperations(true))
      .catch(error => { if (!controller.signal.aborted && error instanceof ApiError && error.status === 401) expire(); });
    const timer = window.setTimeout(expire, Math.max(0, session.expiresAt - Date.now()));
    return () => { controller.abort(); clearTimeout(timer); };
  }, [session]);

  function signOut() {
    setOperations(false);
    setView('objects');
    setSession(undefined);
  }
  function expire() { signOut(); setBanner('Your session ended. Sign in to continue.'); }
  const theme = <button className="iconButton" onClick={() => setDark(!dark)} aria-label={dark ? 'Light theme' : 'Dark theme'}>
    {dark ? <Sun size={18} /> : <Moon size={18} />}
  </button>;
  const brand = <div className="brand"><span><Box size={23} /></span><strong>NexusDB</strong></div>;

  if (!session) return <div className="authLayout">
    <header>{brand}{theme}</header>
    <div className="authBody">
      <div className="authIntro">
        <Database size={48} />
        <h1>Storage with<br />version history.</h1>
        <p>Manage objects, restore historical versions, and inspect your NexusDB cluster.</p>
      </div>
      <Login banner={banner} onSession={value => { setBanner(''); setSession(value); }} />
    </div>
  </div>;

  return <div className="layout">
    <aside className="sidebar">
      {brand}
      <nav aria-label="Workspace">
        <button aria-current={view === 'objects' ? 'page' : undefined} onClick={() => setView('objects')}>
          <FolderOpen size={18} /> Objects
        </button>
        {operations && <button aria-current={view === 'operations' ? 'page' : undefined} onClick={() => setView('operations')}>
          <Activity size={18} /> Operations
        </button>}
      </nav>
      <div className="account"><span className="avatar">{session.username[0].toUpperCase()}</span><span>{session.username}</span>
        <button className="iconButton" aria-label="Sign out" onClick={signOut}><LogOut size={17} /></button>
      </div>
    </aside>
    <main>
      <div className="topbar"><span>Workspace / {view === 'objects' ? 'Objects' : 'Operations'}</span>{theme}</div>
      <div className="content">
        {view === 'operations' && operations
          ? <Operations token={session.token} onExpired={expire} onForbidden={() => { setOperations(false); setView('objects'); }} />
          : <ObjectBrowser token={session.token} onExpired={expire} />}
      </div>
    </main>
  </div>;
}

function Login({ onSession, banner }: { onSession: (session: Session) => void; banner: string }) {
  const [register, setRegister] = useState(false);
  const [error, setError] = useState('');
  const [pending, setPending] = useState(false);
  const [notice, setNotice] = useState('');
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    const body = { username: String(data.get('username')).trim().toLowerCase(), password: String(data.get('password')) };
    setError(''); setNotice(''); setPending(true);
    try {
      if (register) {
        await json('/api/v1/auth/register', undefined, post(body));
        setRegister(false); setNotice('Account created. Sign in to open the workspace.');
      } else {
        const result = await json<{ accessToken: string; expiresIn: number }>('/api/v1/auth/login', undefined, post(body));
        onSession({ username: body.username, token: result.accessToken, expiresAt: Date.now() + result.expiresIn * 1000 });
      }
    } catch (failure) { setError(errorText(failure)); }
    finally { setPending(false); }
  }
  return <form className="panel login" onSubmit={submit}>
    <h2>{register ? 'Create an account' : 'Sign in'}</h2>
    {(notice || banner) && <p role="status">{notice || banner}</p>}
    {error && <p className="error" role="alert">{error}</p>}
    <label>Username<input name="username" required pattern="[a-z0-9][a-z0-9_\-]{2,63}" autoComplete="username" /></label>
    <label>Password<input name="password" type="password" required minLength={12}
      autoComplete={register ? 'new-password' : 'current-password'} /></label>
    <button className="primary" disabled={pending}>{pending ? 'Working…' : register ? 'Create account' : 'Sign in'}<ArrowRight size={16} /></button>
    <button type="button" className="link" disabled={pending} onClick={() => { setError(''); setNotice(''); setRegister(!register); }}>
      {register ? 'Back to sign in' : 'Create an account'}
    </button>
  </form>;
}
