import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import vm from 'node:vm';
import { randomUUID } from 'node:crypto';

const source = await readFile(new URL('../../main/resources/META-INF/resources/copilot-cloud/cloud-plugin.js', import.meta.url), 'utf8');

async function harness(email = 'person@example.com', startTracking = true) {
  const nodes = new Map();
  const timers = new Map();
  const elements = new Map();
  const sent = [];
  const localSent = [];
  const logs = [];
  const listeners = new Map();
  let clock = 0;
  let ready;
  let loginChecks = 0;
  let config;
  class Element {
    isConnected = true;
    attachShadow() {
      const shadow = {
        set innerHTML(html) {
          for (const [, tagName, id] of html.matchAll(/<([\w-]+)\b[^>]*\bid="([^"]+)"/g)) {
            nodes.set(id, {
              tagName,
              value: id === 'profile' ? 'prod' : '', textContent: '', hidden: false,
              disabled: false, events: new Map(),
              addEventListener(event, callback) { this.events.set(event, callback); },
              validate() { return Boolean(this.value) && new RegExp(`^(?:${this.pattern})$`, 'v').test(this.value); },
              removeAttribute(attribute) { delete this[attribute]; }
            });
          }
          const pattern = html.match(/\bpattern="([^"]+)"/);
          if (pattern) nodes.get('profile').pattern = pattern[1];
        },
        getElementById: id => nodes.get(id)
      };
      this.shadowRoot = shadow;
    }
    getClientRects() { return this.invisible ? [] : [{}]; }
  }
  const document = {
    visibilityState: 'visible',
    addEventListener: (name, callback) => listeners.set(name, callback),
    removeEventListener: name => listeners.delete(name)
  };
  const window = {};
  vm.runInNewContext(source, {
    window, document, HTMLElement: Element, crypto: { randomUUID }, URL, Date,
    console: Object.fromEntries(['info', 'warn', 'debug', 'error'].map(level => [level, (...args) => logs.push({ level, args })])),
    requestAnimationFrame: callback => queueMicrotask(() => callback(0)),
    customElements: {
      get: tag => elements.get(tag) || (tag.startsWith('vaadin-') ? Element : undefined),
      define: (tag, value) => elements.set(tag, value),
      upgrade() {},
      whenDefined: tag => {
        if (tag.startsWith('vaadin-')) return Promise.resolve(Element);
        assert.equal(tag, 'copilot-main');
        return new Promise(resolve => { ready = resolve; });
      }
    },
    setTimeout: (callback, delay) => { const id = randomUUID(); timers.set(id, { callback, at: clock + delay }); return id; },
    clearTimeout: id => timers.delete(id)
  });
  assert.equal(window.Vaadin, undefined, 'register after Copilot has initialized its globals');
  const uiState = {
    activeMode: 'test', userInfo: email ? { email } : undefined,
    setLoginCheckActive(value) { assert.equal(value, true); loginChecks++; }
  };
  window.Vaadin = { copilot: { plugins: [], _uiState: uiState } };
  ready();
  await new Promise(resolve => setImmediate(resolve));
  window.Vaadin.copilot.plugins[0].init({
    addPanel: panel => { config = panel; },
    send: (command, data) => (command === 'cloud-preview-context' ? localSent : sent).push({ command, data })
  });
  const panel = new (elements.get(config.tag))();
  const actions = new (elements.get(config.actionsTag))();
  actions.connectedCallback?.();
  panel.connectedCallback();
  await Promise.resolve();
  function advance(milliseconds) {
    const target = clock + milliseconds;
    while (true) {
      const next = [...timers].filter(([, timer]) => timer.at <= target).sort((a, b) => a[1].at - b[1].at)[0];
      if (!next) break;
      clock = next[1].at;
      timers.delete(next[0]);
      next[1].callback();
    }
    clock = target;
  }
  const respond = (data, request = sent.at(-1) || localSent.at(-1)) => panel.handleMessage({
    command: 'cloud-preview-result', data: { ...data, requestId: request.data.requestId }
  });
  const state = {
    projectRoot: '/detected/project', signedIn: Boolean(email), email: email || '',
    canUpload: Boolean(email), status: 'CREATED', activeProfile: 'prod', serverUrl: 'http://localhost:8000/'
  };
  if (startTracking) {
    respond({ projectRoot: state.projectRoot, serverUrl: state.serverUrl }, localSent.at(-1));
    panel.refresh(); // Explicit user interaction before every test that exercises remote polling.
  }
  return { panel, actions, nodes, sent, localSent, logs, timers, config, advance, respond, state, uiState, document,
    listeners, loginChecks: () => loginChecks };
}

test('registers only in Test mode and fills the project root and default profile', async () => {
  const h = await harness();
  assert.deepEqual(Object.keys(h.config.toolbarOptions.allowedModesWithOrder), ['test']);
  assert.equal(h.config.header, 'Cloud Preview');
  assert.ok(h.config.tag.startsWith('copilot-'));
  assert.ok(h.config.actionsTag.startsWith('copilot-'));
  h.respond(h.state);
  assert.equal(h.nodes.get('root').value, '/detected/project');
  assert.equal(h.nodes.get('profile').value, 'prod');
  assert.equal(h.nodes.get('upload').disabled, false);
  h.panel.disconnectedCallback();
});

test('supports the Copilot dialog open and resize layout lifecycle', async () => {
  const h = await harness();
  h.respond(h.state);
  h.panel.invisible = true;
  h.advance(2000);
  assert.equal(h.sent.length, 1);
  h.panel.invisible = false;
  // Copilot calls requestLayoutUpdate().finally(...) on open and awaits it on resize.
  let opened = false;
  const layout = h.panel.requestLayoutUpdate();
  assert.equal(typeof layout.finally, 'function');
  assert.equal(h.sent.length, 1, 'waits for the dialog layout before polling');
  await layout.finally(() => { opened = true; });
  assert.equal(opened, true);
  assert.equal(h.sent.length, 2, 'opening a panel immediately resumes status polling');
  await h.panel.requestLayoutUpdate();
  assert.equal(h.sent.length, 2, 'resize does not overlap the pending status request');
  const pendingLayout = h.panel.requestLayoutUpdate();
  h.panel.disconnectedCallback();
  await pendingLayout;
  assert.equal(h.sent.length, 2, 'pending layout work is harmless after closing the panel');
  assert.equal(h.timers.size, 0);
});

test('signed-out upload button opens the native Copilot login check without sending login commands', async () => {
  const h = await harness(null);
  h.respond(h.state);
  assert.equal(h.nodes.get('upload').disabled, false);
  assert.match(h.nodes.get('upload').textContent, /login required/);
  const count = h.sent.length;
  h.nodes.get('upload').events.get('click')({ preventDefault() {}, stopPropagation() {} });
  assert.equal(h.loginChecks(), 1);
  assert.equal(h.sent.length, count);
  h.uiState.userInfo = { email: 'signed-in@example.com' };
  h.advance(2000);
  h.respond({ ...h.state, signedIn: true, email: 'signed-in@example.com', canUpload: true });
  assert.equal(h.nodes.get('upload').textContent, 'Upload');
  assert.equal(h.nodes.get('upload').disabled, false);
  h.panel.disconnectedCallback();
});

test('upload sends only the selected profile and preserves edited input during status polls', async () => {
  const h = await harness();
  h.respond(h.state);
  h.nodes.get('profile').value = 'staging';
  h.nodes.get('profile').events.get('input')();
  h.advance(2000);
  h.respond(h.state);
  assert.equal(h.nodes.get('profile').value, 'staging');
  h.panel.upload();
  const request = h.sent.at(-1);
  assert.equal(request.command, 'cloud-preview-upload');
  assert.deepEqual(Object.keys(request.data).sort(), ['profile', 'requestId']);
  assert.equal(request.data.profile, 'staging');
  assert.equal(h.nodes.get('upload').disabled, true);
  h.panel.upload();
  assert.equal(h.sent.at(-1), request, 'no duplicate upload');
  h.panel.handleMessage({ command: 'cloud-preview-progress', data: { requestId: request.data.requestId, phase: 'Uploading source ZIP…' } });
  assert.equal(h.nodes.get('upload').textContent, 'Uploading source ZIP…');
  h.respond({ ...h.state, status: 'UPLOADED', activeProfile: 'staging', canUpload: false }, request);
  assert.equal(h.sent.at(-1).command, 'cloud-preview-state');
  h.respond({ ...h.state, status: 'RUNNING', deploymentStatus: 'RUNNING', canUpload: false,
    previewUrl: 'http://preview.example.test', remainingSeconds: 123 });
  assert.equal(h.nodes.get('preview').href, 'http://preview.example.test/');
  assert.equal(h.nodes.get('preview').hidden, false);
  assert.match(h.nodes.get('details').textContent, /running.*123 seconds/i);
  assert.equal(h.nodes.get('upload').textContent, 'Upload again');
  assert.equal(h.nodes.get('upload').disabled, false);
  h.panel.disconnectedCallback();
});

test('polls every two seconds, never overlaps requests, and ignores stale responses', async () => {
  const h = await harness();
  h.advance(10000);
  assert.equal(h.sent.length, 1, 'waits for pending state request');
  h.respond(h.state);
  h.advance(1999);
  assert.equal(h.sent.length, 1);
  h.advance(1);
  assert.equal(h.sent.length, 2);
  h.respond({ ...h.state, projectRoot: '/stale' }, h.sent[0]);
  assert.equal(h.nodes.get('root').value, '/detected/project');
  h.respond({ ...h.state, status: 'RUNNING', canUpload: false });
  h.advance(2000);
  assert.equal(h.sent.length, 3, 'continues polling running projects for expiry and runtime changes');
  h.panel.disconnectedCallback();
  assert.equal(h.timers.size, 0);
  assert.equal(h.listeners.size, 0);
});

test('pauses requests outside Test mode, in hidden tabs, or when the panel is closed', async () => {
  const h = await harness();
  h.respond(h.state);
  h.uiState.activeMode = 'edit';
  h.advance(2000);
  assert.equal(h.sent.length, 1);
  h.uiState.activeMode = 'test';
  h.document.visibilityState = 'hidden';
  h.advance(2000);
  assert.equal(h.sent.length, 1);
  h.document.visibilityState = 'visible';
  h.panel.invisible = true;
  h.advance(2000);
  assert.equal(h.sent.length, 1);
  h.panel.invisible = false;
  h.advance(2000);
  assert.equal(h.sent.length, 2);
  h.panel.disconnectedCallback();
  h.advance(100000);
  assert.equal(h.sent.length, 2);
});

test('backs off transient status failures and retains a known preview link', async () => {
  const h = await harness();
  h.respond({ ...h.state, status: 'RUNNING', previewUrl: 'http://existing.example.test', canUpload: false });
  h.advance(2000);
  h.respond({ error: 'Status unavailable', signedIn: true, canUpload: false });
  assert.equal(h.nodes.get('preview').hidden, false);
  h.advance(3999);
  assert.equal(h.sent.length, 2);
  h.advance(1);
  assert.equal(h.sent.length, 3);
  h.respond(h.state);
  assert.equal(h.nodes.get('error').hidden, true);
  h.advance(2000);
  assert.equal(h.sent.length, 4, 'successful poll resets retry delay');
  h.panel.disconnectedCallback();
});

test('keeps upload errors visible across successful polls and never retries an upload automatically', async () => {
  const h = await harness();
  h.respond(h.state);
  h.panel.upload();
  h.respond({ error: 'Upload rejected', errorCode: 'UPLOAD_NOT_ALLOWED' });
  h.respond(h.state);
  assert.equal(h.nodes.get('error').textContent, 'Upload rejected');
  h.advance(2000);
  assert.equal(h.sent.filter(request => request.command === 'cloud-preview-upload').length, 1);
  h.panel.disconnectedCallback();
});

test('clears another account preview and refuses executable preview URLs', async () => {
  const h = await harness();
  h.respond({ ...h.state, previewUrl: 'javascript:alert(1)' });
  assert.equal(h.nodes.get('preview').hidden, true);
  h.advance(2000);
  h.respond({ ...h.state, previewUrl: 'http://existing.example.test' });
  assert.equal(h.nodes.get('preview').hidden, false);
  h.advance(2000);
  h.respond({ signedIn: false, canUpload: false, projectRoot: '/detected/project', email: '' });
  assert.equal(h.nodes.get('preview').hidden, true);
  h.panel.disconnectedCallback();
});

test('header refresh requests status and server information is plain content', async () => {
  const h = await harness();
  h.respond(h.state);
  assert.equal(h.nodes.get('root').tagName, 'vaadin-text-field');
  assert.equal(h.nodes.get('profile').tagName, 'vaadin-text-field');
  assert.equal(h.nodes.get('upload').tagName, 'vaadin-button');
  assert.equal(h.panel.$('account'), undefined);
  assert.equal(h.nodes.has('info-popover'), false);
  assert.equal(h.nodes.has('info'), false);
  assert.equal(h.nodes.get('server').textContent, 'Cloud server: http://localhost:8000/');
  assert.match(h.nodes.get('updated').textContent, /^Last updated:/);
  let prevented = false;
  let stopped = false;
  h.nodes.get('refresh').events.get('click')({
    preventDefault() { prevented = true; }, stopPropagation() { stopped = true; }
  });
  assert.equal(prevented, true);
  assert.equal(stopped, true);
  assert.equal(h.sent.length, 2);
  h.respond({ ...h.state, serverUrl: 'http://localhost:8001/' });
  assert.equal(h.nodes.get('server').textContent, 'Cloud server: http://localhost:8001/');
  assert.deepEqual(h.logs, [], 'the plugin emits no client diagnostic logs');
  h.panel.disconnectedCallback();
});

test('allows repeated uploads, explains queued and failed states, and waits while starting', async () => {
  const h = await harness();
  h.respond(h.state);
  h.nodes.get('profile').value = 'invalid profile';
  h.panel.upload();
  assert.equal(h.sent.length, 1, 'invalid profile never starts an upload');
  h.advance(2000);
  h.respond({ ...h.state, status: 'UPLOADED', canUpload: false });
  assert.equal(h.nodes.get('upload').textContent, 'Upload again');
  assert.equal(h.nodes.get('upload').disabled, false);
  assert.match(h.nodes.get('details').textContent, /queued.*link/);
  h.advance(2000);
  h.respond({ ...h.state, status: 'FAILED', canUpload: false });
  assert.equal(h.nodes.get('upload').textContent, 'Retry deployment');
  assert.equal(h.nodes.get('upload').disabled, false);
  assert.match(h.nodes.get('details').textContent, /Deployment failed.*new process/);
  h.advance(2000);
  h.respond({ ...h.state, status: 'STARTING', canUpload: false });
  assert.equal(h.nodes.get('upload').textContent, 'Starting…');
  assert.equal(h.nodes.get('upload').disabled, true);
  assert.match(h.nodes.get('details').textContent, /starting.*link/);
  h.panel.disconnectedCallback();
});

test('profile pattern supports browser Unicode sets and icon SVG uses the supported src property', async () => {
  const h = await harness();
  const pattern = new RegExp(`^(?:${h.nodes.get('profile').pattern})$`, 'v');
  for (const value of ['prod', 'qa-1', 'my_profile', 'A'.repeat(64)]) assert.equal(pattern.test(value), true, value);
  for (const value of ['', '-prod', 'prod,dev', 'two words', 'A'.repeat(65)]) assert.equal(pattern.test(value), false, value);
  const icon = h.nodes.get('refresh-icon');
  assert.equal(icon.svg, undefined, 'serialized SVG must not be assigned to the Lit-only property');
  assert.match(icon.src, /^data:image\/svg\+xml,/);
  assert.match(decodeURIComponent(icon.src.split(',')[1]), /<svg.*<path /);
  h.panel.disconnectedCallback();
});

test('opening first detects the root then fetches existing preview information automatically', async () => {
  const h = await harness('person@example.com', false);
  assert.equal(h.localSent.length, 1);
  assert.equal(h.sent.length, 0);
  assert.equal(h.nodes.get('upload').disabled, true);
  assert.equal(h.nodes.get('upload').textContent, 'Detecting project…');
  h.panel.upload();
  assert.equal(h.sent.length, 0, 'no upload until root is known');
  h.respond({ projectRoot: '/detected/project', serverUrl: 'http://localhost:8000/' }, h.localSent[0]);
  assert.equal(h.nodes.get('upload').disabled, false);
  assert.equal(h.nodes.get('upload').textContent, 'Upload');
  assert.equal(h.sent.length, 1);
  assert.equal(h.sent[0].command, 'cloud-preview-state');
  h.respond({ ...h.state, status: 'RUNNING', previewUrl: 'http://existing.example.test' });
  assert.equal(h.nodes.get('preview').hidden, false);
  assert.equal(h.nodes.get('preview').href, 'http://existing.example.test/');
  await h.panel.requestLayoutUpdate();
  const requestCount = h.sent.length;
  assert.equal(h.sent.length, requestCount, 'help does not start a separate status request');
  h.respond(h.state);
  h.advance(2000);
  assert.equal(h.sent.length, requestCount + 1, 'status continues polling after opening');
  h.panel.disconnectedCallback();
});

test('a failed cloud check does not prevent retrying upload once the root is detected', async () => {
  const h = await harness();
  h.respond({ ...h.state, status: '', canUpload: false, error: 'The cloud server request timed out.' });
  assert.equal(h.nodes.get('upload').disabled, false);
  h.panel.upload();
  assert.equal(h.sent.at(-1).command, 'cloud-preview-upload');
  h.panel.disconnectedCallback();
});

test('signed-out users also wait for root detection before opening the native login check', async () => {
  const h = await harness(null, false);
  h.panel.upload();
  assert.equal(h.loginChecks(), 0);
  assert.equal(h.nodes.get('upload').disabled, true);
  h.respond({ projectRoot: '/detected/project', serverUrl: 'http://localhost:8000/' }, h.localSent[0]);
  assert.equal(h.nodes.get('upload').disabled, false);
  h.panel.upload();
  assert.equal(h.loginChecks(), 1);
  assert.equal(h.sent.length, 1, 'only the open-time state request has been sent');
  assert.equal(h.sent[0].command, 'cloud-preview-state');
  h.panel.disconnectedCallback();
});

test('explains a running deployment with no returned preview URL', async () => {
  const h = await harness();
  h.respond({ ...h.state, status: 'RUNNING', previewUrl: '', deploymentStatus: 'RUNNING' });
  assert.equal(h.nodes.get('preview').hidden, true);
  assert.match(h.nodes.get('details').textContent, /server has not returned a preview link/);
  h.panel.disconnectedCallback();
});

test('failed and missing previews upload a fresh snapshot without client diagnostic logs', async () => {
  for (const remote of [{ status: 'FAILED' }, { status: 'RUNNING', deploymentStatus: 'MISSING' }]) {
    const h = await harness();
    h.respond({ ...h.state, ...remote, failure: { stage: 'BUILD_IMAGE', message: 'Image build failed' } });
    assert.equal(h.nodes.get('upload').textContent, 'Retry deployment');
    assert.equal(h.nodes.get('upload').disabled, false);
    assert.match(h.nodes.get('error').textContent, /BUILD_IMAGE: Image build failed/);
    h.panel.upload();
    const request = h.sent.at(-1);
    assert.equal(request.command, 'cloud-preview-upload');
    assert.equal(h.sent.filter(entry => entry.command === 'cloud-preview-restart').length, 0);
    assert.deepEqual(h.logs, []);
    h.panel.disconnectedCallback();
  }
});
