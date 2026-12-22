import { useCallback, useEffect, useRef, useState } from 'react';
import { api, ApiError, loadSession, saveSession } from './api.js';
import { accuracyLabel, explain, formatAge } from './errors.js';
import MapView from './MapView.jsx';

export default function App() {
  const [session, setSession] = useState(() => loadSession());
  const onSignedIn = useCallback((next) => {
    saveSession(next);
    setSession(next);
  }, []);
  const onSignedOut = useCallback(() => {
    saveSession(null);
    setSession(null);
  }, []);

  return session ? (
    <Dashboard session={session} onSignedOut={onSignedOut} />
  ) : (
    <Auth onSignedIn={onSignedIn} />
  );
}

function Auth({ onSignedIn }) {
  const [mode, setMode] = useState('login');
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [secret, setSecret] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const submit = async (event) => {
    event.preventDefault();
    setBusy(true);
    setError('');
    try {
      const body =
        mode === 'login'
          ? { email, password }
          : { email, password, registration_secret: secret };
      const res = await api(`/api/auth/${mode === 'login' ? 'login' : 'register'}`, {
        method: 'POST',
        body,
      });
      onSignedIn({ token: res.token, user: res.user });
    } catch (err) {
      setError(explain(err.code, err.message));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="auth-page">
      <form className="card auth-card" onSubmit={submit}>
        <div className="brand-row">
          <span className="brand-dot" aria-hidden="true" />
          <h1>PocketFinder</h1>
        </div>
        <p className="muted">
          Find your own phone when it is misplaced. The app stays dormant until you ask.
        </p>

        <div className="tabs" role="tablist">
          <button
            type="button"
            role="tab"
            aria-selected={mode === 'login'}
            className={mode === 'login' ? 'tab active' : 'tab'}
            onClick={() => setMode('login')}
          >
            Sign in
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={mode === 'register'}
            className={mode === 'register' ? 'tab active' : 'tab'}
            onClick={() => setMode('register')}
          >
            Create owner account
          </button>
        </div>

        <label>
          Email
          <input
            type="email"
            autoComplete="username"
            required
            value={email}
            onChange={(e) => setEmail(e.target.value)}
          />
        </label>
        <label>
          Password
          <input
            type="password"
            autoComplete={mode === 'login' ? 'current-password' : 'new-password'}
            required
            minLength={mode === 'register' ? 10 : 1}
            value={password}
            onChange={(e) => setPassword(e.target.value)}
          />
        </label>
        {mode === 'register' && (
          <label>
            Registration secret (only if the server requires one)
            <input
              type="password"
              autoComplete="off"
              value={secret}
              onChange={(e) => setSecret(e.target.value)}
            />
          </label>
        )}

        {error && <div className="banner error">{error}</div>}

        <button className="primary" type="submit" disabled={busy}>
          {busy ? 'Please wait…' : mode === 'login' ? 'Sign in' : 'Create account'}
        </button>
        {mode === 'register' && (
          <p className="hint">
            Account creation is only open for the first owner, or with the server’s
            REGISTRATION_SECRET. Single-owner backends link newly installed phones to this
            account automatically; otherwise devices can be added with the code shown on the phone.
          </p>
        )}
      </form>
    </div>
  );
}

function Dashboard({ session, onSignedOut }) {
  const token = session.token;
  const [devices, setDevices] = useState([]);
  const [selectedId, setSelectedId] = useState(null);
  const [view, setView] = useState(null);
  const [loading, setLoading] = useState(true);
  const [polling, setPolling] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);
  const [showAdd, setShowAdd] = useState(false);
  const pollDeadlineRef = useRef(0);

  const handleApiError = useCallback(
    (err) => {
      if (err instanceof ApiError && err.status === 401) {
        onSignedOut();
        return true;
      }
      setError({ code: err.code, message: err.message });
      return false;
    },
    [onSignedOut]
  );

  const loadDevices = useCallback(
    async (preferId) => {
      try {
        const me = await api('/api/auth/me', { token });
        setDevices(me.devices);
        setSelectedId((prev) => {
          const want = preferId ?? prev;
          if (want && me.devices.some((d) => d.id === want)) return want;
          return me.devices[0]?.id ?? null;
        });
        setError(null);
      } catch (err) {
        handleApiError(err);
      } finally {
        setLoading(false);
      }
    },
    [token, handleApiError]
  );

  useEffect(() => {
    loadDevices();
  }, [loadDevices]);

  const loadView = useCallback(
    async (id) => {
      if (!id) {
        setView(null);
        return;
      }
      try {
        const next = await api(`/api/devices/${id}/location`, { token });
        setView(next);
        if (next.request?.status === 'pending') {
          const expires = Date.parse(next.request.expires_at);
          pollDeadlineRef.current = (Number.isFinite(expires) ? expires : Date.now()) + 130_000;
          setPolling(true);
        } else {
          setPolling(false);
        }
      } catch (err) {
        if (!handleApiError(err)) setView(null);
      }
    },
    [token, handleApiError]
  );

  useEffect(() => {
    setPolling(false);
    setBusy(false);
    setView(null);
    setError(null);
    if (selectedId) loadView(selectedId);
  }, [selectedId, loadView]);

  // Polls only while a lookup this browser started is in flight (bounded).
  useEffect(() => {
    if (!polling || !selectedId) return undefined;
    let stopped = false;
    let timer = null;
    let failures = 0;

    const tick = async () => {
      try {
        const next = await api(`/api/devices/${selectedId}/location`, { token });
        if (stopped) return;
        failures = 0;
        setView(next);
        setDevices((list) => list.map((d) => (d.id === next.device.id ? { ...d, ...next.device } : d)));
        const status = next.request?.status;
        if (status && status !== 'pending') {
          setPolling(false);
          setBusy(false);
          return;
        }
        if (Date.now() > pollDeadlineRef.current) {
          setPolling(false);
          setBusy(false);
          loadDevices(selectedId);
          return;
        }
        timer = setTimeout(tick, 1000);
      } catch (err) {
        if (stopped) return;
        // A cold Render instance or a brief TLS/network blip should not abort a
        // lookup that is already running on the phone: retry a few times.
        const transient =
          !(err instanceof ApiError) || err.status === 0 || err.status >= 500;
        if (transient && failures < 10 && Date.now() < pollDeadlineRef.current) {
          failures += 1;
          timer = setTimeout(tick, 1500);
          return;
        }
        setPolling(false);
        setBusy(false);
        handleApiError(err);
      }
    };

    tick();
    return () => {
      stopped = true;
      clearTimeout(timer);
    };
  }, [polling, selectedId, token, handleApiError, loadDevices]);

  const findPhone = async () => {
    if (!selectedId || busy) return;
    setBusy(true);
    setError(null);
    try {
      const res = await api(`/api/devices/${selectedId}/find`, { method: 'POST', token });
      pollDeadlineRef.current = Date.parse(res.expires_at) + 130_000;
      setPolling(true);
    } catch (err) {
      if (err instanceof ApiError && err.code === 'REQUEST_IN_PROGRESS') {
        // A lookup is already running (e.g. another tab): follow its result.
        pollDeadlineRef.current = Date.now() + 190_000;
        setPolling(true);
        return;
      }
      setBusy(false);
      handleApiError(err);
    }
  };

  const claimDevice = async (code) => {
    const res = await api('/api/devices/claim', { method: 'POST', token, body: { claim_code: code } });
    setShowAdd(false);
    await loadDevices(res.device.id);
  };

  const selected = devices.find((d) => d.id === selectedId) || null;
  const request = view?.request || null;
  const location = view?.location || null;
  const waiting = polling || request?.status === 'pending';

  return (
    <div className="app">
      <header className="topbar">
        <div className="brand-row">
          <span className="brand-dot" aria-hidden="true" />
          <strong>PocketFinder</strong>
        </div>
        <div className="topbar-right">
          <span className="muted small">{session.user?.email}</span>
          <button className="link" type="button" onClick={onSignedOut}>
            Sign out
          </button>
        </div>
      </header>

      <main className="layout">
        <aside className="sidebar">
          <div className="sidebar-head">
            <span className="section-title">Devices</span>
            <button className="secondary small-btn" type="button" onClick={() => setShowAdd((v) => !v)}>
              {showAdd ? 'Cancel' : 'Add device'}
            </button>
          </div>

          {showAdd && <AddDevice onClaim={claimDevice} onCancel={() => setShowAdd(false)} />}

          {loading && <p className="muted small">Loading…</p>}
          {!loading && devices.length === 0 && !showAdd && (
            <p className="muted small">
              No device linked yet. Install Compass on the phone and open it once: on a
              single-owner backend it registers and links here automatically. Otherwise use{' '}
              <strong>Add device</strong> with the code shown on the phone.
            </p>
          )}

          <ul className="device-list">
            {devices.map((d) => (
              <li key={d.id}>
                <button
                  type="button"
                  className={d.id === selectedId ? 'device-item active' : 'device-item'}
                  onClick={() => setSelectedId(d.id)}
                >
                  <span className="device-name">{d.model || d.manufacturer || 'Android device'}</span>
                  <span className="muted small">
                    {d.push_ready ? 'push ready' : 'push not ready'} ·{' '}
                    {d.last_seen_at ? `seen ${formatAge((Date.now() - Date.parse(d.last_seen_at)) / 1000)}` : 'never seen'}
                  </span>
                </button>
              </li>
            ))}
          </ul>
        </aside>

        <section className="content">
          {!selected && (
            <div className="card">
              <h2>Find your phone</h2>
              <p className="muted">
                Install Compass on your Android phone and open it once: it registers itself
                and, on a single-owner backend, links to your account automatically. Then approve
                location access. After that the app sleeps until you press Find.
              </p>
            </div>
          )}

          {selected && (
            <>
              <div className="card">
                <div className="device-head">
                  <div>
                    <h2>{selected.model || selected.manufacturer || 'Android device'}</h2>
                    <p className="muted small">
                      {[selected.manufacturer, selected.model, selected.android_version ? `Android ${selected.android_version}` : null]
                        .filter(Boolean)
                        .join(' · ')}
                      {selected.app_version ? ` · app ${selected.app_version}` : ''}
                    </p>
                  </div>
                  <button className="primary find-btn" type="button" onClick={findPhone} disabled={busy}>
                    {waiting ? 'Looking…' : 'Find my phone'}
                  </button>
                </div>

                <div className="chips">
                  <span className={selected.push_ready ? 'chip ok' : 'chip warn'}>
                    {selected.push_ready ? 'Push ready' : 'Push not ready — open the app on the phone'}
                  </span>
                  {selected.permissions?.fine === false && (
                    <span className="chip warn">Precise location not granted on phone</span>
                  )}
                  {selected.permissions?.background === false && (
                    <span className="chip warn">Background location not granted</span>
                  )}
                  {selected.permissions?.location_enabled === false && (
                    <span className="chip warn">Location services are off on phone</span>
                  )}
                </div>
              </div>

              {error && (
                <div className="banner error" role="alert">
                  {explain(error.code, error.message)}
                </div>
              )}

              {waiting && (
                <div className="card state-card">
                  <div className="spinner" aria-hidden="true" />
                  <div>
                    <strong>Asking the phone for its location…</strong>
                    <p className="muted small">
                      The push wakes the phone, it acquires a fix and answers. This usually takes
                      5–30 seconds and stops by itself.
                    </p>
                  </div>
                </div>
              )}

              {!waiting && request && request.status === 'failed' && (
                <div className="banner error" role="alert">
                  <strong>Lookup failed{request.error?.code ? ` (${request.error.code})` : ''}: </strong>
                  {explain(request.error?.code, request.error?.message)}
                </div>
              )}

              {!waiting && request && request.status === 'expired' && (
                <div className="banner error" role="alert">
                  <strong>No answer in time: </strong>
                  {explain('REQUEST_EXPIRED')}
                </div>
              )}

              {!waiting && request && request.status === 'completed' && location && (
                <LocationCard
                  location={location}
                  request={request}
                  isLatestLookup={location.request_id === request.id}
                  device={selected}
                  onRefresh={() => loadView(selected.id)}
                />
              )}

              {!waiting && request && request.status === 'completed' && !location && (
                <div className="banner error">The lookup completed but no location was stored.</div>
              )}

              {!request && selected && (
                <div className="card">
                  <p className="muted">
                    No lookup has been made for this phone yet. Press <strong>Find my phone</strong>{' '}
                    to ask it once for its location.
                  </p>
                </div>
              )}
            </>
          )}
        </section>
      </main>
    </div>
  );
}

function AddDevice({ onClaim, onCancel }) {
  const [code, setCode] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const submit = async (event) => {
    event.preventDefault();
    setBusy(true);
    setError('');
    try {
      await onClaim(code.trim().toUpperCase());
    } catch (err) {
      setError(explain(err.code, err.message));
    } finally {
      setBusy(false);
    }
  };

  return (
    <form className="add-device" onSubmit={submit}>
      <label>
        8-character code shown on the phone
        <input
          value={code}
          onChange={(e) => setCode(e.target.value.toUpperCase())}
          placeholder="ABCD2345"
          maxLength={9}
          autoCapitalize="characters"
          autoComplete="off"
          spellCheck={false}
          required
        />
      </label>
      {error && <div className="banner error">{error}</div>}
      <div className="row">
        <button className="primary small-btn" type="submit" disabled={busy || code.trim().length < 8}>
          {busy ? 'Linking…' : 'Link device'}
        </button>
        <button className="link" type="button" onClick={onCancel}>
          Cancel
        </button>
      </div>
    </form>
  );
}

function LocationCard({ location, request, isLatestLookup, device, onRefresh }) {
  const [, tick] = useState(0);
  useEffect(() => {
    const id = setInterval(() => tick((n) => n + 1), 1000);
    return () => clearInterval(id);
  }, []);

  const ageSeconds = Math.max(0, (Date.now() - Date.parse(location.captured_at)) / 1000) || location.age_seconds;
  const fresh = !location.is_cached && ageSeconds <= 30;
  const accuracy = accuracyLabel(location.accuracy);
  const captured = new Date(location.captured_at);

  return (
    <div className="card location-card">
      <div className="location-head">
        <div>
          <div className="row wrap">
            <span className={fresh ? 'chip ok' : 'chip warn'}>{fresh ? 'Fresh fix' : 'Cached fix'}</span>
            <span className={`chip acc-${accuracy.level}`}>{accuracy.label}</span>
            {!isLatestLookup && <span className="chip warn">From an earlier lookup</span>}
          </div>
          <p className="muted small">
            Captured {captured.toLocaleString()} ({formatAge(ageSeconds)}) · via {location.provider}
            {location.battery_percentage != null ? ` · battery ${location.battery_percentage}%` : ''}
          </p>
        </div>
        <button className="link" type="button" onClick={onRefresh}>
          Refresh
        </button>
      </div>

      {!fresh && (
        <div className="banner warn">
          This position was not acquired just now. It is shown with its real timestamp
          ({formatAge(ageSeconds)}), not as a live location.
        </div>
      )}

      <MapView latitude={location.latitude} longitude={location.longitude} accuracy={location.accuracy} />

      <dl className="facts">
        <div>
          <dt>Latitude</dt>
          <dd>{location.latitude.toFixed(6)}</dd>
        </div>
        <div>
          <dt>Longitude</dt>
          <dd>{location.longitude.toFixed(6)}</dd>
        </div>
        <div>
          <dt>Accuracy</dt>
          <dd>±{location.accuracy < 10 ? location.accuracy.toFixed(1) : Math.round(location.accuracy)} m</dd>
        </div>
        {location.altitude != null && (
          <div>
            <dt>Altitude</dt>
            <dd>{Math.round(location.altitude)} m</dd>
          </div>
        )}
        {location.speed != null && (
          <div>
            <dt>Speed</dt>
            <dd>{(location.speed * 3.6).toFixed(1)} km/h</dd>
          </div>
        )}
        {location.bearing != null && (
          <div>
            <dt>Bearing</dt>
            <dd>{Math.round(location.bearing)}°</dd>
          </div>
        )}
        <div>
          <dt>Battery</dt>
          <dd>{location.battery_percentage != null ? `${location.battery_percentage}%` : 'unknown'}</dd>
        </div>
        <div>
          <dt>Lookup</dt>
          <dd>{request.id}</dd>
        </div>
        <div>
          <dt>Phone</dt>
          <dd>{device.model || device.id}</dd>
        </div>
      </dl>
    </div>
  );
}
