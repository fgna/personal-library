const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const source = fs.readFileSync(require('node:path').join(__dirname, '../android-settings.js'), 'utf8');

// Minimal DOM double for the settings sheet. Run the real script, bridge calls,
// option rendering and change handlers against synthetic service responses.
function harness(shared, lang = 'en') {
  const elements = new Map();
  class Element {
    constructor() { this.children = []; this.style = {}; this.value = ''; }
    set innerHTML(html) {
      this.html = html;
      for (const match of html.matchAll(/id="([^"]+)"/g)) {
        const node = new Element();
        node.id = match[1];
        elements.set(node.id, node);
      }
    }
    set textContent(text) { this.text = text; this.children = []; }
    get textContent() { return this.text; }
    appendChild(child) { this.children.push(child); if (child.id) elements.set(child.id, child); }
    querySelector(selector) { return elements.get(selector.slice(1)); }
    addEventListener() {}
    remove() { elements.delete(this.id); }
  }
  const document = {
    createElement() { return new Element(); },
    getElementById(id) { return elements.get(id); },
    querySelector() { return null; },
    documentElement: {},
    body: new Element()
  };
  const native = {
    getLanguage: () => lang,
    isManualOverride: () => false,
    getLlmModelStatus: () => {
      shared.reads++;
      const status = shared.error || (shared.selected
        ? (shared.api < 6 ? 'OLD_API' : shared.models.some(m => m.id === shared.selected) ? 'READY' : 'MODEL_REMOVED')
        : (shared.defaultReady ? 'READY' : shared.models.length ? 'DEFAULT_NOT_READY' : 'NO_MODELS'));
      const scan = shared.selectedProfileId && shared.selectedProfileId !== 'on-device'
        ? ((shared.profiles || []).some(p => p.id === shared.selectedProfileId) ? 'READY' : 'PROFILE_REMOVED')
        : status;
      return JSON.stringify({ ...shared, selectedId: shared.selected, status: scan, scanStatus: scan });
    },
    setLlmModelId: id => {
      if (shared.failSave) return false;
      shared.selected = id;
      shared.selectedProfileId = 'on-device';
      return true;
    },
    setLlmScanProfile: id => {
      shared.selected = '';
      shared.selectedProfileId = id;
      return true;
    },
    setLlmTextProfile: id => { shared.selectedTextProfileId = id; return true; }
  };
  const window = { AndroidBookSource: native, LIB_CONFIG: { lang } };
  vm.runInNewContext(source, { window, document, console, MutationObserver: class { observe() {} } });
  return { open: () => window.__openAndroidSettings(), close: () => elements.get('android-settings-overlay').remove(),
    select: () => elements.get('android-scan-model'), textSelect: () => elements.get('android-text-profile'), status: () => elements.get('android-model-status').textContent };
}
const service = () => ({ selected: '', api: 6, defaultReady: true, activeName: 'Default', reads: 0,
  models: [{ id: 'm1', name: 'Gemma vision' }, { id: 'm2', name: '<Renamable & model>' }] });

test('real settings handler renders names and saves stable IDs, including default', () => {
  const shared = service();
  const ui = harness(shared);
  ui.open();
  assert.deepEqual(ui.select().children.map(x => [x.value,x.textContent]), [
    ['', 'Use service default'], ['m1','Gemma vision'], ['m2','<Renamable & model>']
  ]);
  assert.equal(ui.select().value, '');
  ui.select().value = 'm2';
  ui.select().onchange();
  assert.equal(shared.selected, 'm2');
  assert.match(ui.status(), /<Renamable & model>/);
  ui.close();
  shared.models[1].name = 'Renamed';
  ui.open();
  assert.equal(ui.select().value, 'm2');
  assert.match(ui.status(), /Renamed/);
  const reopened = harness(shared);
  reopened.open();
  assert.equal(reopened.select().value, 'm2');
  reopened.select().value = '';
  reopened.select().onchange();
  assert.equal(shared.selected, '');
  assert.match(reopened.status(), /Default/);
  assert.ok(shared.reads >= 5);
});

test('removed ID stays selected and recoverable; no silent substitution', () => {
  const shared = service();
  shared.selected = 'removed';
  const ui = harness(shared, 'de');
  ui.open();
  assert.equal(ui.select().value, 'removed');
  assert.equal(ui.select().children.at(-1).disabled, true);
  assert.equal(ui.select().children[0].textContent, 'Service-Standard verwenden');
  assert.match(ui.status(), /nicht verfügbar/);
  assert.equal(shared.selected, 'removed');
  ui.select().value = 'm1';
  ui.select().onchange();
  assert.equal(shared.selected, 'm1');
});

test('old API disables explicit image model choices but leaves default available', () => {
  const shared = service();
  shared.api = 2;
  shared.selected = 'm1';
  const ui = harness(shared);
  ui.open();
  assert.equal(ui.select().children[0].disabled, false);
  assert.ok(ui.select().children.slice(1).every(x => x.disabled));
  assert.match(ui.status(), /Update Android LLM Service/);
  ui.select().value = '';
  ui.select().onchange();
  assert.equal(shared.selected, '');
});

test('service timeout and missing service keep choice and allow default reset', () => {
  for (const error of ['TIMEOUT','NO_SERVICE','SERVICE_ERROR']) {
    const shared = service();
    shared.selected = 'm1';
    shared.error = error;
    shared.models = [];
    const ui = harness(shared);
    ui.open();
    assert.equal(ui.select().value, 'm1');
    assert.match(ui.status(), /Android LLM Service/);
    ui.select().value = '';
    ui.select().onchange();
    assert.equal(shared.selected, '');
  }
});

test('no imported models and failed preference write are actionable', () => {
  const shared = service();
  shared.models = [];
  shared.defaultReady = false;
  const ui = harness(shared);
  ui.open();
  assert.match(ui.status(), /Import a model/);
  assert.equal(ui.select().children.length, 1);
  ui.close();
  shared.models = service().models;
  shared.failSave = true;
  ui.open();
  ui.select().value = 'm1';
  ui.select().onchange();
  assert.equal(ui.select().value, '');
  assert.equal(shared.selected, '');
  assert.match(ui.status(), /Could not save/);
});


test('LAN and agent profiles render from the service, with capability and destination', () => {
  const shared = service();
  shared.profiles = [
    { id: 'on-device', label: 'On-device', ready: true, supportsImage: true },
    { id: 'lan-abc', label: 'LAN', modelName: 'Qwen', server: 'Home server', ready: true, supportsImage: true },
    { id: 'agent-xyz', label: 'Pydantic AI', server: 'Agent-Server', ready: true, type: 'agent', supportsImage: false },
    { id: 'text-only', label: 'Text model', ready: true, supportsImage: false }
  ];
  const ui = harness(shared);
  ui.open();
  const lan = ui.select().children.find(o => o.value === 'profile:lan-abc');
  assert.equal(lan.disabled, false);
  assert.match(lan.textContent, /LAN · Qwen · Sends photos and metadata to Home server/);
  const agent = ui.select().children.find(o => o.value === 'profile:agent-xyz');
  assert.equal(agent.disabled, true);
  assert.match(agent.textContent, /Pydantic AI/);
  assert.equal(ui.textSelect().children.find(o => o.value === 'agent-xyz').disabled, false);
  ui.select().value = 'profile:lan-abc';
  ui.select().onchange();
  ui.textSelect().value = 'agent-xyz';
  ui.textSelect().onchange();
  assert.equal(shared.selectedProfileId, 'lan-abc');
  assert.equal(shared.selectedTextProfileId, 'agent-xyz');
  const reopened = harness(shared);
  reopened.open();
  assert.equal(reopened.select().value, 'profile:lan-abc');
  assert.equal(reopened.textSelect().value, 'agent-xyz');
  shared.profiles = [];
  reopened.close();
  reopened.open();
  assert.equal(reopened.select().value, 'profile:lan-abc');
  assert.equal(reopened.textSelect().value, 'agent-xyz');
  assert.match(reopened.status(), /Profile unavailable/);
});
