import { useEffect, useState } from 'react';
import { Activity, Database, HardDrive, RefreshCw, Server, Shield, Workflow } from 'lucide-react';
import { ApiError, bytes, errorText, json, time } from './api';

type Topology = {
  generation: number; virtualNodes: number; nodes: { id: string; state: string }[];
  observed: Record<string, { reachable: boolean; checkedAt: string }>;
  distribution: { node: string; chunks: number; bytes: number }[];
};
type Repair = { id: string; target: string; state: string; attempts: number; lastError: string | null };
type Metric = { measurements: { statistic: string; value: number }[] };
const metrics = {
  logical: 'nexus.store.logical.bytes', unique: 'nexus.store.unique.bytes', savings: 'nexus.store.dedup.saved.bytes',
  replicaBytes: 'nexus.store.replica.catalog.bytes', extra: 'nexus.store.replication.extra.bytes',
  ready: 'nexus.store.replicas.ready', unhealthy: 'nexus.store.replicas.unhealthy',
  backlog: 'nexus.store.repairs.backlog', under: 'nexus.store.chunks.under.replicated',
  postgres: 'nexus.store.postgres.up', redis: 'nexus.store.redis.up',
  http: 'http.server.requests', waiting: 'nexus.storage.transfers.waiting',
} as const;
type Values = Partial<Record<keyof typeof metrics, Metric>>;
const metricValue = (values: Values, key: keyof Values, statistic = 'VALUE') => {
  const value = values[key]?.measurements.find(item => item.statistic === statistic)?.value;
  return value !== undefined && Number.isFinite(value) && value >= 0 ? value : undefined;
};
const format = (value: number | undefined, formatter = (n: number) => n.toLocaleString()) => value === undefined ? '—' : formatter(value);
const service = (value: number | undefined) => format(value, n => n === 1 ? 'Up' : 'Down');

export function Operations({ token, onExpired, onForbidden }: { token: string; onExpired: () => void; onForbidden: () => void }) {
  const [topology, setTopology] = useState<Topology>();
  const [repairs, setRepairs] = useState<Repair[]>();
  const [values, setValues] = useState<Values>({});
  const [health, setHealth] = useState<string>();
  const [updated, setUpdated] = useState<Date>();
  const [faults, setFaults] = useState<string[]>([]);
  const [loading, setLoading] = useState(true);
  const [revision, setRevision] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    const options = { signal: controller.signal };
    let timer: number;
    async function read<T>(path: string, missing = false): Promise<T | undefined> {
      try { return await json<T>(path, token, options); }
      catch (error) {
        if (missing && error instanceof ApiError && error.status === 404) return undefined;
        throw error;
      }
    }
    async function load() {
      setLoading(true);
      const names = Object.keys(metrics) as (keyof Values)[];
      const probes = await Promise.allSettled([
        read<Topology>('/internal/admin/storage/topology', true),
        read<Repair[]>('/internal/admin/storage/repairs', true),
        read<{ status: string }>('/actuator/health'),
        Promise.allSettled(names.map(name => read<Metric>('/actuator/metrics/' + metrics[name], true))),
      ] as const);
      if (controller.signal.aborted) return;
      const [ring, jobs, app, measurements] = probes;
      const stats = measurements.status === 'fulfilled' ? measurements.value : [];
      const errors = [...probes, ...stats].flatMap(item => item.status === 'rejected' ? [item.reason] : []);
      if (errors.some(error => error instanceof ApiError && error.status === 401)) { onExpired(); return; }
      if (errors.some(error => error instanceof ApiError && error.status === 403)) { onForbidden(); return; }
      setTopology(ring.status === 'fulfilled' ? ring.value : undefined);
      setRepairs(jobs.status === 'fulfilled' ? jobs.value : undefined);
      setHealth(app.status === 'fulfilled' ? app.value?.status : undefined);
      setValues(Object.fromEntries(stats.flatMap((item, index) =>
        item.status === 'fulfilled' && item.value ? [[names[index], item.value]] : [])));
      setFaults([...new Set(errors.map(errorText))]);
      setUpdated(new Date()); setLoading(false);
      timer = window.setTimeout(load, 15_000);
    }
    void load();
    return () => { controller.abort(); clearTimeout(timer); };
  }, [token, revision]);

  const count = metricValue(values, 'http', 'COUNT');
  const seconds = metricValue(values, 'http', 'TOTAL_TIME');
  const average = count && seconds !== undefined ? (seconds / count) * 1000 : undefined;
  const max = metricValue(values, 'http', 'MAX');
  const cards = [
    { name: 'Logical storage', value: format(metricValue(values, 'logical'), bytes), icon: Database },
    { name: 'Unique chunks', value: format(metricValue(values, 'unique'), bytes), icon: HardDrive },
    { name: 'Deduplication savings', value: format(metricValue(values, 'savings'), bytes), icon: Workflow },
    { name: 'Replication overhead', value: format(metricValue(values, 'extra'), bytes), icon: Shield },
  ];
  return <>
    <div className="heading"><div><h1>Operations</h1><p>Storage topology, replica repair and coordinator metrics.</p></div>
      <button onClick={() => setRevision(value => value + 1)} disabled={loading}><RefreshCw size={16} /> Refresh</button></div>
    {updated && <p className="muted mini">Last fetched {updated.toLocaleTimeString()} · Refreshes every 15 seconds</p>}
    {!updated && loading && <p role="status">Loading cluster data…</p>}
    {faults.map(message => <p key={message} className="error" role="alert">{message}</p>)}
    <div className="stats">{cards.map(({ name, value, icon: Icon }) =>
      <section className="panel stat" key={name}><Icon size={20} /><span>{name}</span><strong>{value}</strong></section>)}</div>
    <section className="panel topology">
      <div className="panelHead"><h2>Cluster topology</h2>{topology && <span className="pill">Generation {topology.generation}</span>}</div>
      {!topology ? <p className="empty">Distributed topology unavailable.</p> : <>
        <div className="coordinator"><Activity size={20} /><div><strong>Coordinator</strong><small>{topology.virtualNodes} virtual nodes per storage node</small></div></div>
        <div className="nodeGrid">{topology.nodes.map(node => {
          const probe = topology.observed[node.id];
          const placed = topology.distribution.find(item => item.node === node.id);
          return <article key={node.id} className="node"><div><Server size={20} /><strong>{node.id}</strong><span className="pill">{node.state}</span></div>
            <p className={probe?.reachable === false ? 'down' : ''}>{probe ? probe.reachable ? 'Reachable' : 'Unreachable' : 'Awaiting probe'}</p>
            <small>{placed ? `${placed.chunks.toLocaleString()} primary placements · ${bytes(placed.bytes)}` : 'No primary placements reported'}</small>
            {probe && <small>Checked {time(probe.checkedAt)}</small>}
          </article>;
        })}</div>
      </>}
    </section>
    <div className="opsGrid">
      <section className="panel">
        <div className="panelHead"><h2>Replica health &amp; repair</h2></div>
        <dl><dt>Ready replicas</dt><dd>{format(metricValue(values, 'ready'))}</dd>
          <dt>Unhealthy replicas</dt><dd>{format(metricValue(values, 'unhealthy'))}</dd>
          <dt>Under-replicated chunks</dt><dd>{format(metricValue(values, 'under'))}</dd>
          <dt>Cataloged replica bytes</dt><dd>{format(metricValue(values, 'replicaBytes'), bytes)}</dd>
          <dt>Queued or running repairs</dt><dd>{format(metricValue(values, 'backlog'))}</dd></dl>
        <div className="jobs"><h3>Recent repair jobs</h3>
          {!repairs?.length && <p>{repairs ? 'No recent repair jobs.' : 'Repair status unavailable.'}</p>}
          {repairs?.slice(0, 10).map(job => <div key={job.id}><span>{job.target}</span><span className="pill">{job.state}</span>
            <small>{job.attempts} attempts{job.lastError ? ` · ${job.lastError}` : ''}</small></div>)}</div>
      </section>
      <section className="panel">
        <div className="panelHead"><h2>System health &amp; performance</h2></div>
        <dl><dt>Actuator health</dt><dd>{health ?? '—'}</dd>
          <dt>PostgreSQL</dt><dd>{service(metricValue(values, 'postgres'))}</dd>
          <dt>Redis</dt><dd>{service(metricValue(values, 'redis'))}</dd>
          <dt>HTTP requests since start</dt><dd>{format(count)}</dd>
          <dt>Mean HTTP latency since start</dt><dd>{format(average, n => `${n.toFixed(1)} ms`)}</dd>
          <dt>Recorded HTTP max latency</dt><dd>{format(max, n => `${(n * 1000).toFixed(1)} ms`)}</dd>
          <dt>Waiting transfers</dt><dd>{format(metricValue(values, 'waiting'))}</dd></dl>
      </section>
    </div>
  </>;
}
