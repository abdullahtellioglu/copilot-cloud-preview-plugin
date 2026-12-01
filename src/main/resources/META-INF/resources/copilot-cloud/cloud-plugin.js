// Copilot classifies controls by this prefix, including controls in dialog overlays.
const tag = 'copilot-cloud-preview-panel';
const actionsTag = 'copilot-cloud-preview-actions';
let copilot;
let activePanel;

// The module is served directly from the plugin JAR; it has no runtime npm dependencies.
class CloudPreviewPanel extends HTMLElement {
  constructor() {
    super();
    this.model = {};
    this.failures = 0;
    this.attachShadow({ mode: 'open' });
    this.shadowRoot.innerHTML = `
      <style>
        :host { display: block; height: 100%; overflow: auto; padding: 16px; font: inherit; box-sizing: border-box; }
        * { box-sizing: border-box; }
        vaadin-text-field { display: block; width: 100%; margin-bottom: 12px; }
        .actions { margin: 16px 0 12px; }
        vaadin-button { width: 100%; white-space: normal; height: auto; min-height: 36px; padding-block: 8px; }
        p { margin: 8px 0; overflow-wrap: anywhere; }
        small { display: block; opacity: .75; overflow-wrap: anywhere; }
        a { color: var(--lumo-primary-text-color, #1676d2); overflow-wrap: anywhere; }
        [role=alert] { color: var(--lumo-error-text-color, #c22); }
        [hidden] { display: none !important; }
      </style>
      <vaadin-text-field id="root" label="Project root" readonly
        accessible-name="Detected project root" placeholder="Detecting project…"></vaadin-text-field>
      <vaadin-text-field id="profile" label="Profile" value="prod" maxlength="64"
        pattern="[A-Za-z0-9][A-Za-z0-9_\\-]{0,63}" required autocomplete="off"
        error-message="Use 1–64 letters, digits, underscores or hyphens."></vaadin-text-field>
      <div class="actions" role="status" aria-live="polite" aria-atomic="true">
        <vaadin-button id="upload" type="button" theme="primary" disabled>Detecting project…</vaadin-button>
      </div>
      <small id="details"></small>
      <p><a id="preview" target="_blank" rel="noopener noreferrer" hidden>Open preview</a></p>
      <p id="error" role="alert" hidden></p>
      <small id="server"></small>
      <small id="updated"></small>`;
    this.$('profile').addEventListener('input', () => { this.profileEdited = true; });
    this.$('upload').addEventListener('click', event => {
      event.preventDefault();
      event.stopPropagation();
      this.upload();
    });
    this.onVisibility = () => {
      if (document.visibilityState === 'visible') this.poll();
    };
  }

  $(id) { return this.shadowRoot.getElementById(id); }

  send(command, data) {
    copilot.send(command, data);
  }

  // Copilot awaits this hook when its dialog opens and whenever the viewport resizes.
  // The dialog owns the configured/resized dimensions; refresh after its layout settles.
  async requestLayoutUpdate() {
    await new Promise(resolve => requestAnimationFrame(resolve));
    if (!this.active) return;
    this.render();
    if (!this.model.projectRoot) this.loadContext();
    else this.poll();
  }

  connectedCallback() {
    this.active = true;
    this.tracking = true;
    activePanel = this;
    document.addEventListener('visibilitychange', this.onVisibility);
    this.render();
    this.loadContext();
  }

  disconnectedCallback() {
    this.active = false;
    if (activePanel === this) activePanel = null;
    document.removeEventListener('visibilitychange', this.onVisibility);
    for (const timer of [this.pollTimer, this.stateTimer, this.uploadTimer, this.contextTimer]) clearTimeout(timer);
    this.contextRequest = null;
    this.stateRequest = null;
    this.uploadRequest = null;
  }

  visible() {
    return this.active && window.Vaadin.copilot._uiState.activeMode === 'test'
      && document.visibilityState !== 'hidden' && this.getClientRects().length > 0;
  }

  schedule(delay) {
    clearTimeout(this.pollTimer);
    if (this.active) this.pollTimer = setTimeout(() => this.poll(), delay);
  }

  loadContext() {
    if (!this.active || this.contextRequest) return;
    clearTimeout(this.pollTimer);
    const requestId = crypto.randomUUID();
    this.contextRequest = requestId;
    this.contextTimer = setTimeout(() => {
      if (this.contextRequest !== requestId) return;
      this.contextRequest = null;
      this.model.error = 'Project root detection timed out. Refresh to try again.';
      this.render();
    }, 45000);
    this.send('cloud-preview-context', { requestId });
  }

  refresh() {
    this.tracking = true;
    if (!this.model.projectRoot) this.loadContext();
    else this.poll();
  }

  poll() {
    if (!this.active || !this.tracking || !this.model.projectRoot || this.stateRequest) return;
    clearTimeout(this.pollTimer);
    if (!this.visible()) { this.schedule(2000); return; }
    const requestId = crypto.randomUUID();
    this.stateRequest = requestId;
    this.stateTimer = setTimeout(() => {
      if (this.stateRequest !== requestId) return;
      this.stateRequest = null;
      this.model.error = 'Status request timed out. Retrying…';
      this.model.canUpload = false;
      this.failures++;
      this.render();
      this.schedule(this.retryDelay());
    }, 45000);
    this.send('cloud-preview-state', { requestId });
  }

  retryDelay() { return Math.min(30000, 2000 * 2 ** Math.min(this.failures, 4)); }

  upload() {
    if (!this.model.projectRoot || this.uploadRequest || this.model.uploading) {
      return;
    }
    const state = window.Vaadin.copilot._uiState;
    if (!state.userInfo?.email) {
      state.setLoginCheckActive(true);
      return;
    }
    const retrying = needsRetry(this.model);
    if (!retrying && ['STARTING', 'TERMINATING'].includes(this.model.status)) return;
    const profile = this.$('profile');
    if (!profile.validate()) return;
    this.tracking = true;
    this.operationError = '';
    this.phase = retrying ? 'Preparing a fresh snapshot…' : 'Preparing upload…';
    this.model.failure = {};
    this.uploadRequest = crypto.randomUUID();
    this.uploadTimer = setTimeout(() => {
      this.uploadRequest = null;
      this.phase = '';
      this.operationError = 'Preview operation timed out. Check server status before retrying.';
      this.render();
      this.poll();
    }, 480000);
    this.render();
    this.send('cloud-preview-upload', {
      requestId: this.uploadRequest, profile: profile.value.trim()
    });
  }

  handleMessage({ command, data }) {
    if (!['cloud-preview-result', 'cloud-preview-progress'].includes(command)) return false;
    if (!this.active) return true;
    if (command === 'cloud-preview-result' && data.requestId === this.contextRequest) {
      clearTimeout(this.contextTimer);
      this.contextRequest = null;
      this.applyState(data);
      this.render();
      if (data.error) this.pollTimer = setTimeout(() => this.loadContext(), 2000);
      else this.poll();
      return true;
    }
    if (command === 'cloud-preview-progress') {
      if (data.requestId === this.uploadRequest) { this.phase = data.phase; this.render(); }
      return true;
    }
    if (data.requestId === this.uploadRequest) {
      clearTimeout(this.uploadTimer);
      this.uploadRequest = null;
      this.phase = '';
      this.operationError = data.error || '';
      if (!data.error) this.applyState(data);
      this.render();
      this.poll();
      return true;
    }
    if (data.requestId !== this.stateRequest) return true;
    clearTimeout(this.stateTimer);
    this.stateRequest = null;
    this.applyState(data);
    this.failures = data.error ? this.failures + 1 : 0;
    if (!data.error) this.updatedAt = new Date();
    this.render();
    this.schedule(data.error ? this.retryDelay() : 2000);
    return true;
  }

  applyState(data) {
    // Avoid showing a previous account's preview after sign-out or account switching.
    if ('signedIn' in data && (!data.signedIn || ('email' in data && this.model.email && data.email !== this.model.email))) {
      this.model = {};
    }
    this.model = { ...this.model, error: '', ...data };
    if (data.activeProfile && !this.profileEdited) this.$('profile').value = data.activeProfile;
  }

  render() {
    const m = this.model;
    const user = window.Vaadin.copilot._uiState.userInfo;
    const signedIn = Boolean(user?.email);
    const busy = Boolean(this.uploadRequest || m.uploading);
    this.$('root').value = m.projectRoot || '';
    const retrying = needsRetry(m);
    const blocked = !retrying && ['STARTING', 'TERMINATING'].includes(m.status);
    this.$('upload').disabled = !m.projectRoot || busy || Boolean(blocked);
    this.$('upload').textContent = !m.projectRoot ? 'Detecting project…'
      : busy ? this.phase || 'Uploading…'
      : !signedIn ? 'Upload (Vaadin login required)'
      : this.$('upload').disabled ? m.error ? 'Status unavailable' : projectStatus(m)
      : retrying ? 'Retry deployment' : m.status && m.status !== 'CREATED' ? 'Upload again' : 'Upload';
    this.$('profile').disabled = busy;
    const details = [busy ? this.phase || 'A preview operation is in progress…' : previewExplanation(m, signedIn)];
    if (m.status === 'RUNNING') details.push(`Expires in ${Math.max(0, m.remainingSeconds || 0)} seconds`);
    if (!retrying && ['RUNNING', 'UPLOADED'].includes(m.status)) {
      details.push('Uploading again replaces the previous preview.');
    }
    this.$('details').textContent = details.join(' · ');
    const url = safeUrl(m.previewUrl);
    this.$('preview').hidden = !url;
    if (url) { this.$('preview').href = url; this.$('preview').textContent = `Open preview: ${url}`; }
    else this.$('preview').removeAttribute('href');
    const error = this.operationError || m.error || (m.failure?.message
      ? `${m.failure.stage ? m.failure.stage + ': ' : ''}${m.failure.message}` : '');
    this.$('error').textContent = error;
    this.$('error').hidden = !error;
    this.$('server').textContent = `Cloud server: ${m.serverUrl || 'Detecting…'}`;
    this.$('updated').textContent = this.updatedAt ? `Last updated: ${this.updatedAt.toLocaleString()}` : 'Not updated yet';
  }
}

function needsRetry(model) {
  return model.status === 'FAILED' || ['FAILED', 'MISSING'].includes(model.deploymentStatus);
}

function previewExplanation(model, signedIn) {
  if (!model.projectRoot) return 'Detecting the project root before checking for an existing preview.';
  if (!signedIn) return 'Sign in with Vaadin to check existing previews and upload.';
  if (model.error) return 'Could not refresh preview information. You can retry with the header refresh button.';
  if (model.status === 'FAILED' || model.deploymentStatus === 'FAILED') return 'Deployment failed. Retry deployment starts a new process on the server by uploading a fresh snapshot.';
  if (model.status === 'TERMINATED') return 'The previous preview has stopped. Upload again to create a new preview.';
  if (model.status === 'TERMINATING') return 'The previous preview is stopping. Wait before uploading again.';
  if (model.status === 'UPLOADED') return 'Source uploaded. Deployment is queued; the preview link will appear when ready.';
  if (model.status === 'STARTING') return 'Deployment is starting. The preview link will appear when ready.';
  if (model.status === 'CREATED') return 'This project has not been uploaded yet.';
  if (model.status === 'RUNNING') {
    if (['MISSING', 'PENDING', 'NOT_DEPLOYED'].includes(model.deploymentStatus)) {
      return `The preview is currently unavailable (${model.deploymentStatus.toLowerCase()}).${model.deploymentStatus === 'MISSING' ? ' Retry deployment uploads a fresh snapshot and starts a new process on the server.' : ''}`;
    }
    return safeUrl(model.previewUrl) ? 'Preview is running.' : 'Deployment is running, but the server has not returned a preview link yet.';
  }
  return 'Checking for an existing preview…';
}

function projectStatus(model) {
  const labels = { CREATED: 'Preparing project…', UPLOADED: 'Queued', STARTING: 'Starting…',
    RUNNING: 'Running', TERMINATING: 'Terminating…', TERMINATED: 'Terminated', FAILED: 'Failed' };
  const status = labels[model.status] || 'Connecting…';
  if (model.status === 'RUNNING' && model.deploymentStatus && model.deploymentStatus !== 'RUNNING') {
    return `${status} · ${model.deploymentStatus.toLowerCase()}`;
  }
  return status;
}

// The header action has no overlays and does not modify the application UI.
class CloudPreviewActions extends HTMLElement {
  constructor() {
    super();
    this.attachShadow({ mode: 'open' });
    this.shadowRoot.innerHTML = `
      <style>:host { display: flex; align-items: center; } vaadin-button { margin: 0; }</style>
      <vaadin-button id="refresh" type="button" theme="icon tertiary" aria-label="Refresh status" title="Refresh status">
        <vaadin-icon id="refresh-icon"></vaadin-icon>
      </vaadin-button>`;
    const refreshSvg = '<svg viewBox="0 0 24 24" xmlns="http://www.w3.org/2000/svg"><path d="M17.65 6.35A7.95 7.95 0 0 0 12 4a8 8 0 1 0 7.75 10h-2.1A6 6 0 1 1 12 6c1.66 0 3.14.69 4.22 1.78L13 11h8V3z"/></svg>';
    this.shadowRoot.getElementById('refresh-icon').src = `data:image/svg+xml,${encodeURIComponent(refreshSvg)}`;
    this.shadowRoot.getElementById('refresh').addEventListener('click', event => {
      event.preventDefault();
      event.stopPropagation();
      activePanel?.refresh();
    });
  }
}

function safeUrl(value) {
  try {
    const url = new URL(value);
    return ['http:', 'https:'].includes(url.protocol) && !url.username && !url.password ? url.href : null;
  } catch { return null; }
}

if (!customElements.get(tag)) {
  customElements.define(tag, CloudPreviewPanel);
  customElements.define(actionsTag, CloudPreviewActions);
  // Copilot replaces its plugin array during bootstrap; register once that is complete.
  customElements.whenDefined('copilot-main')
    .then(() => Promise.all(['vaadin-text-field', 'vaadin-button', 'vaadin-icon']
      .map(name => customElements.whenDefined(name))))
    .then(() => window.Vaadin.copilot.plugins.push({
    init(api) {
      copilot = api;
      api.addPanel({
        header: 'Cloud Preview', tag, actionsTag,
        position: { top: 100, left: 100, width: 440, height: 380 },
        toolbarOptions: { iconKey: 'upload', allowedModesWithOrder: { test: 50 } }
      });
    }
  }));
}
