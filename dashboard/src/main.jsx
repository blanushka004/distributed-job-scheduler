import React, { useEffect, useRef, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { Activity, CalendarClock, Clock3, Layers3, Play, Plus, X } from 'lucide-react';
import { BrowserRouter, Link, NavLink, Route, Routes, useNavigate, useParams, useSearchParams } from 'react-router-dom';
import './style.css';
import { submissionHeaders } from './submissionKeys.mjs';

const apiUnavailable = 'The scheduling API is unavailable. It may be starting up.';
const apiTimeout = 'The scheduling API is taking longer than expected.';

async function api(path, options = {}) {
  const { signal: parentSignal, ...request } = options;
  const timeout = AbortSignal.timeout(8000);
  const signal = parentSignal ? AbortSignal.any([parentSignal, timeout]) : timeout;
  const headers = { 'Content-Type': 'application/json', ...request.headers };
  try {
    if (request.method && request.method !== 'GET') {
      const csrf = await api('/csrf', { signal });
      if (csrf.token) headers[csrf.headerName] = csrf.token;
    }
    const response = await fetch('/api' + path, { ...request, headers, signal });
    if (response.status === 204) return null;
    const isJson = response.headers.get('content-type')?.includes('json');
    if (response.status >= 500 || (!isJson && (response.ok || response.status === 404))) {
      throw new Error(apiUnavailable);
    }
    if (response.status === 401) {
      throw new Error('Sign in with your scheduler operator account to continue.');
    }
    const body = isJson ? await response.json() : null;
    if (!response.ok) throw new Error(body?.message || `Request failed (${response.status})`);
    return body;
  } catch (error) {
    if (parentSignal?.aborted) throw error;
    if (timeout.aborted) throw new Error(apiTimeout);
    if (error instanceof TypeError) throw new Error(apiUnavailable);
    throw error;
  }
}

function useResource(path) {
  const [resource, setResource] = useState({ path, data: null, error: '' });
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    let timer;
    let failures = 0;
    async function refresh() {
      try {
        const data = await api(path, { signal: controller.signal });
        if (controller.signal.aborted) return;
        failures = 0;
        setResource({ path, data, error: '' });
      } catch (error) {
        if (controller.signal.aborted) return;
        failures++;
        setResource(previous => ({
          path, data: previous.path === path ? previous.data : null, error: error.message
        }));
      }
      const delay = failures ? Math.min(30000, 5000 * 2 ** (failures - 1)) : 1500;
      timer = setTimeout(refresh, delay);
    }
    refresh();
    return () => { controller.abort(); clearTimeout(timer); };
  }, [path, revision]);
  return {
    ...(resource.path === path ? resource : { data: null, error: '' }),
    reload: () => setRevision(value => value + 1)
  };
}

const formatTime = value => value ? new Intl.DateTimeFormat(undefined, {
  month: 'short', day: 'numeric', year: 'numeric', hour: '2-digit',
  minute: '2-digit', second: '2-digit', timeZone: 'UTC', hourCycle: 'h23'
}).format(new Date(value)) : '—';

const label = value => value?.toLowerCase().replaceAll('_', ' ').replace(/^./, first => first.toUpperCase());
const runStatuses = ['QUEUED', 'RUNNING', 'RETRY_WAIT', 'SUCCEEDED', 'FAILED'];
const badgeTone = {
  SUCCEEDED: 'green', ACTIVE: 'green', RUNNING: 'blue', RETRY_WAIT: 'amber',
  FAILED: 'red', EXPIRED: 'amber', STALE_COMPLETION_REJECTED: 'red'
};

function Badge({ value }) {
  return <span className={`badge ${badgeTone[value] || 'neutral'}`}>{label(value)}</span>;
}

function PageHeading({ title, description, children }) {
  return <header className="page-heading"><div><h1>{title}</h1><p>{description}</p></div>{children}</header>;
}

function DataPanel({ title, columns, data, error, empty, icon: Icon, children, pagination, onRetry }) {
  return <section className="panel" aria-label={title}>
    <div className="panel-heading"><h2>{title}</h2><span className="meta">All times UTC</span></div>
    {error && <p className="error" role="alert">{error}</p>}
    {data?.length > 0 ? <div className="table-scroll"><table>
      <thead><tr>{columns.map(column => <th key={column} scope="col">{column}</th>)}</tr></thead>
      <tbody>{children}</tbody>
    </table></div> : <div className="empty">
      <span className="empty-icon"><Icon size={22} /></span>
      <p>{error ? 'Live data is temporarily unavailable' : data ? empty : 'Loading…'}</p>
      {error && onRetry && <button onClick={onRetry}>Retry now</button>}
    </div>}
    {pagination}
  </section>;
}

const templates = {
  statement: JSON.stringify({ accountId: 'AC-1001', openingBalance: 1000,
    entries: [{ description: 'Deposit', amount: 250 }] }, null, 2),
  test: JSON.stringify({ delayMs: 1000, failAttempts: 1 }, null, 2)
};

function ScheduleForm({ close, onCreated }) {
  const dialog = useRef(null);
  const submissionKeys = useRef(new Map());
  useEffect(() => {
    const element = dialog.current;
    element.showModal();
    return () => element.close();
  }, []);
  const [kind, setKind] = useState('once');
  const [handler, setHandler] = useState('statement');
  const [policy, setPolicy] = useState('SKIP');
  const [payload, setPayload] = useState(templates.statement);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  async function submit(event) {
    event.preventDefault();
    setError('');
    setBusy(true);
    const fields = new FormData(event.currentTarget);
    try {
      const config = kind === 'once' ? { at: new Date(fields.get('at')).toISOString() } : {
        cron: fields.get('cron'), misfirePolicy: policy,
        ...(policy === 'SKIP' ? { graceSeconds: Number(fields.get('grace')) } :
          { catchUpLimit: Number(fields.get('limit')) })
      };
      const body = JSON.stringify({
        name: fields.get('name'), handler, payload: JSON.parse(payload),
        maxAttempts: Number(fields.get('attempts')), ...config
      });
      await api('/schedules', {
        method: 'POST', body, headers: submissionHeaders(submissionKeys.current, '/schedules', body)
      });
      submissionKeys.current.delete('/schedules');
      onCreated();
    } catch (failure) {
      setError(failure.message);
    } finally {
      setBusy(false);
    }
  }
  return <dialog ref={dialog} className="schedule-dialog" aria-labelledby="schedule-title"
    onCancel={event => { event.preventDefault(); close(); }}>
    <div className="dialog-header"><h2 id="schedule-title">New schedule</h2>
      <button type="button" className="icon-button" aria-label="Close" onClick={close}><X size={20} /></button>
    </div>
    <form onSubmit={submit}>
      <label>Name<input autoFocus required maxLength={160} name="name" placeholder="Monthly account statement" /></label>
      <div className="form-grid">
        <label>Handler<select value={handler} onChange={event => {
          setHandler(event.target.value); setPayload(templates[event.target.value]);
        }}><option value="statement">Statement generation</option><option value="test">Test handler</option></select></label>
        <label>Frequency<select value={kind} onChange={event => setKind(event.target.value)}>
          <option value="once">One-time</option><option value="recurring">Recurring</option>
        </select></label>
      </div>
      {kind === 'once' ? <label>Run at (your local time)<input required type="datetime-local" name="at" /></label> : <>
        <label>Cron expression (UTC)<input required name="cron" defaultValue="0 0 0 1 * *" spellCheck={false} />
          <small>Six fields starting with seconds</small></label>
        <div className="form-grid">
          <label>Missed occurrences<select value={policy} onChange={event => setPolicy(event.target.value)}>
            <option value="SKIP">Skip missed runs</option><option value="CATCH_UP">Catch up</option>
          </select></label>
          {policy === 'SKIP' ? <label key="grace">Grace (seconds)<input required name="grace" type="number" min="0" max="3600" defaultValue="2" /></label> :
            <label key="limit">Catch-up limit<input required name="limit" type="number" min="1" max="100" defaultValue="5" /></label>}
        </div>
      </>}
      <label>Maximum attempts<input required name="attempts" type="number" min="1" max="20" defaultValue="3" /></label>
      <label>Payload (JSON)<textarea rows="6" required spellCheck={false} value={payload} onChange={event => setPayload(event.target.value)} /></label>
      {error && <p role="alert" className="error">{error}</p>}
      <footer><button type="button" onClick={close}>Cancel</button>
        <button type="submit" className="primary" disabled={busy}>{busy ? 'Creating…' : 'Create schedule'}</button></footer>
    </form>
  </dialog>;
}

function Pagination({ before, data, change }) {
  if (!before && data?.length !== 100) return null;
  return <div className="pagination">
    {before && <button onClick={() => change('')}>Newest</button>}
    {data?.length === 100 && <button onClick={() => change(data.at(-1).id)}>Older records</button>}
  </div>;
}

function SchedulePage() {
  const [params, setParams] = useSearchParams();
  const before = params.get('before') || '';
  const { data, error, reload } = useResource(`/schedules?before=${Number(before)}`);
  const [showForm, setShowForm] = useState(false);
  const [actionError, setActionError] = useState('');
  const submissionKeys = useRef(new Map());
  const [pending, setPending] = useState(null);
  const navigate = useNavigate();

  async function action(schedule, run) {
    setPending(schedule.id);
    setActionError('');
    try {
      const path = `/schedules/${schedule.id}` + (run ? '/runs' : '');
      const result = await api(path, run ?
        { method: 'POST', headers: submissionHeaders(submissionKeys.current, path) } :
        { method: 'PATCH', body: JSON.stringify({ paused: !schedule.paused }) });
      if (run) {
        submissionKeys.current.delete(path);
        navigate(`/runs/${result.id}`);
      } else {
        reload();
      }
    } catch (failure) {
      setActionError(failure.message);
    } finally {
      setPending(null);
    }
  }

  return <>
    <PageHeading title="Schedules" description="Manage when jobs run and how they handle missed occurrences.">
      <button className="primary" onClick={() => setShowForm(true)}><Plus size={18} /> New schedule</button>
    </PageHeading>
    <DataPanel title="Schedule inventory" columns={['Schedule', 'Timing', 'Next run', 'Status', 'Actions']}
      data={data} error={actionError || error} onRetry={reload} empty="No schedules yet" icon={CalendarClock}
      pagination={<Pagination before={before} data={data} change={value => setParams(value ? { before: value } : {})} />}>
      {data?.map(item => <tr key={item.id}>
        <td><Link className="row-title" to={`/runs?scheduleId=${item.id}`}>{item.name}</Link>
          <span className="sub">{label(item.handler)}</span></td>
        <td>{item.cron ? <><code>{item.cron}</code><span className="sub">{item.misfire_policy === 'SKIP' ?
          `Skip after ${item.grace_seconds}s` : `Catch up · limit ${item.catch_up_limit}`}</span></> : 'One-time'}</td>
        <td>{item.next_fire_at && item.paused ? 'Paused' : formatTime(item.next_fire_at)}</td>
        <td><Badge value={item.paused ? 'PAUSED' : item.next_fire_at ? 'ACTIVE' : 'ELAPSED'} /></td>
        <td><div className="actions">
          <button disabled={pending !== null} onClick={() => action(item, true)}><Play size={14} /> Run now</button>
          {item.next_fire_at && <button disabled={pending !== null} onClick={() => action(item, false)}>
            {item.paused ? 'Resume' : 'Pause'}</button>}
        </div></td>
      </tr>)}
    </DataPanel>
    {showForm && <ScheduleForm close={() => setShowForm(false)}
      onCreated={() => { setShowForm(false); setParams({}); reload(); }} />}
  </>;
}

function RunsPage() {
  const [params, setParams] = useSearchParams();
  const scheduleId = Number(params.get('scheduleId') || 0);
  const before = params.get('before') || '';
  const requestedStatus = params.get('status');
  const status = runStatuses.includes(requestedStatus) ? requestedStatus : '';
  const query = new URLSearchParams({ scheduleId, before: Number(before), status });
  const { data, error, reload } = useResource(`/runs?${query}`);
  function changeStatus(event) {
    const next = new URLSearchParams(params);
    next.delete('before');
    if (event.target.value) next.set('status', event.target.value);
    else next.delete('status');
    setParams(next);
  }
  function change(value) {
    const next = new URLSearchParams(params);
    if (value) next.set('before', value);
    else next.delete('before');
    setParams(next);
  }
  return <>
    <PageHeading title="Runs" description={scheduleId ? `Showing runs for schedule #${scheduleId}.` :
      'Inspect executions, current ownership, and retry timing.'}>
      {scheduleId > 0 && <Link className="button" to="/runs">Show all runs</Link>}
    </PageHeading>
    <label className="run-filter">
      Run status
      <select value={status} onChange={changeStatus}>
        <option value="">All statuses</option>
        {runStatuses.map(value => <option key={value} value={value}>{label(value)}</option>)}
      </select>
    </label>
    <DataPanel title="Execution history" columns={['Run', 'Scheduled time', 'Status', 'Attempt', 'Current worker', 'Retry at']}
      data={data} error={error} onRetry={reload} empty={status ? "No runs match this status" : "No runs yet"} icon={Activity}
      pagination={<Pagination before={before} data={data} change={change} />}>
      {data?.map(run => <tr key={run.id}>
        <td><Link className="row-title" to={`/runs/${run.id}`}>{run.name}</Link>
          <span className="sub">#{run.id} · {label(run.trigger_type)}</span></td>
        <td>{formatTime(run.scheduled_at)}</td><td><Badge value={run.status} /></td>
        <td>{run.attempt_token} / {run.max_attempts}</td><td>{run.worker_id || '—'}</td>
        <td>{formatTime(run.status === 'RETRY_WAIT' ? run.available_at : null)}</td>
      </tr>)}
    </DataPanel>
  </>;
}

function RunDetail() {
  const { id } = useParams();
  const { data: run, error, reload } = useResource(`/runs/${encodeURIComponent(id)}`);
  const navigate = useNavigate();
  const rerunKey = useRef(null);
  const [pendingRun, setPendingRun] = useState(null);
  const [rerunError, setRerunError] = useState(null);
  async function rerun() {
    if (rerunKey.current?.id !== id) {
      rerunKey.current = { id, key: crypto.randomUUID() };
    }
    setPendingRun(id);
    setRerunError(null);
    try {
      const next = await api(`/runs/${id}/rerun`, {
        method: 'POST',
        headers: { 'Idempotency-Key': rerunKey.current.key }
      });
      navigate(`/runs/${next.id}`);
    } catch (failure) {
      setRerunError({ id, message: failure.message });
    } finally {
      setPendingRun(null);
    }
  }
  const timeline = run ? [
    { key: 'queued', title: 'Run queued', time: run.created_at, note: label(run.trigger_type) },
    ...run.attempts.flatMap(attempt => [
      { key: `start-${attempt.token}`, title: 'Worker claimed run', time: attempt.started_at,
        note: `Attempt ${attempt.token} · ${attempt.worker_id}` },
      ...(attempt.ended_at ? [{ key: `end-${attempt.token}`, title: label(attempt.status),
        time: attempt.ended_at, note: `Attempt ${attempt.token} · ${attempt.worker_id}`,
        error: attempt.error }] : [])
    ]),
    ...run.events.map(event => ({ key: `event-${event.id}`, title: label(event.event_type),
      time: event.happened_at, note: `Attempt ${event.token} · ${run.attempts.find(attempt => attempt.token === event.token)?.worker_id ?? "Unknown worker"}` }))
  ].sort((a, b) => a.time.localeCompare(b.time)) : [];
  return <>
    <div className="breadcrumb"><Link to="/runs">Runs</Link> <span>/</span> Run #{id}</div>
    <PageHeading title={run?.name || `Run #${id}`} description={`Run #${id}`}>{run && <div className="actions">
      <Badge value={run.status} />
      {run.status === 'FAILED' && <button onClick={rerun} disabled={pendingRun !== null}>
        {pendingRun === id ? 'Queuing…' : 'Rerun'}
      </button>}
    </div>}</PageHeading>
    {rerunError?.id === id && <p role="alert" className="error">{rerunError.message}</p>}
    {run?.rerun_of && <p>Rerun of <Link to={`/runs/${run.rerun_of}`}>run #{run.rerun_of}</Link></p>}
    {error && <p role="alert" className="error">{error}</p>}
    {run ? <>
      <div className="summary-grid">
        {[
          ['Scheduled (UTC)', formatTime(run.scheduled_at)],
          ['Current worker', run.worker_id || '—'],
          ['Fencing token', `${run.attempt_token} / ${run.max_attempts}`],
          ['Lease expires (UTC)', formatTime(run.lease_until)],
          ['Next retry (UTC)', formatTime(run.status === 'RETRY_WAIT' ? run.available_at : null)]
        ].map(([key, value]) => <div className="metric" key={key}><span>{key}</span><strong>{value}</strong></div>)}
      </div>
      {run.last_error && <p className="error">{run.last_error}</p>}
      <section className="panel timeline-panel">
        <div className="panel-heading"><h2>Run timeline</h2><span className="meta">All times UTC</span></div>
        <ol className="timeline">{timeline.map(event => <li key={event.key}>
          <div><strong>{event.title}</strong><span className="sub">{event.note}</span>
            {event.error && <p className="event-error">{event.error}</p>}</div>
          <time dateTime={event.time}>{formatTime(event.time)}</time>
        </li>)}</ol>
      </section>
      <DataPanel title="Attempts" columns={['Attempt', 'Worker', 'Status', 'Last heartbeat', 'Ended']}
        data={run.attempts} empty="Waiting for a worker" icon={Clock3}>
        {run.attempts.map(attempt => <tr key={attempt.token}>
          <td>#{attempt.token}</td><td>{attempt.worker_id}</td><td><Badge value={attempt.status} /></td>
          <td>{formatTime(attempt.last_heartbeat_at)}</td><td>{formatTime(attempt.ended_at)}</td>
        </tr>)}
      </DataPanel>
      {run.result && <section className="panel">
        <div className="panel-heading"><h2>Committed result</h2><span className="meta">Attempt {run.result.attempt_token}</span></div>
        <pre>{JSON.stringify(run.result.body, null, 2)}</pre>
      </section>}
    </> : error ? <button onClick={reload}>Retry now</button> : <p>Loading…</p>}
  </>;
}

function App() {
  return <BrowserRouter>
    <aside className="sidebar">
      <Link to="/" className="brand"><span className="brand-icon"><Layers3 size={21} /></span><span>Job Scheduler</span></Link>
      <nav aria-label="Main navigation">
        <NavLink end to="/"><CalendarClock size={18} /> Schedules</NavLink>
        <NavLink to="/runs"><Activity size={18} /> Runs</NavLink>
      </nav>
    </aside>
    <main><Routes>
      <Route path="/" element={<SchedulePage />} />
      <Route path="/runs" element={<RunsPage />} />
      <Route path="/runs/:id" element={<RunDetail />} />
      <Route path="*" element={<PageHeading title="Page not found"><Link to="/">Schedules</Link></PageHeading>} />
    </Routes></main>
  </BrowserRouter>;
}

createRoot(document.getElementById('root')).render(<App />);
