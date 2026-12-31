const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

// Run the packaged handlers in their real load order against a delayed Binder bridge.
function harness(lang = 'en', catalog = []) {
  const elements = new Map();
  const timers = [];
  class Element {
    constructor() { this.children = []; this.style = {}; this.value = ''; }
    set innerHTML(html) {
      this.html = html;
      this.checkedRadios = new Map(Array.from(html.matchAll(/<input type="radio" name="([^"]+)" value="([^"]+)" checked/g), match => [match[1], { value: match[2] }]));
      if (/<button[ >]/.test(html)) this.button = new Element();
      for (const match of html.matchAll(/id="([^"]+)"(?: value="([^"]*)")?/g)) {
        const node = new Element();
        node.id = match[1]; node.value = match[2] || '';
        elements.set(node.id, node);
        this.children.push(node);
      }
    }
    appendChild(child) { this.children.push(child); if (child.id) elements.set(child.id, child); }
    querySelector(selector) {
      const radio = selector.match(/^input\[name="([^"]+)"\]:checked$/);
      if (radio) return this.checkedRadios.get(radio[1]);
      return selector === 'button' ? this.button : elements.get(selector.slice(1));
    }
    querySelectorAll() { return []; }
    addEventListener(type, handler) { this[type] = handler; }
    setAttribute() {}
    remove() { elements.delete(this.id); this.children.forEach(child => child.remove()); }
  }
  const header = new Element();
  const document = { body: new Element(), documentElement: {}, createElement: () => new Element(),
    getElementById: id => elements.get(id), querySelector: selector => selector === '#app header' ? header : null };
  const calls = [];
  const native = { getLanguage: () => lang, getLlmModelStatus: () => JSON.stringify({ status: 'READY' }), cancelBookScan: () => calls.push('cancel'),
    retryBookScan: () => calls.push('retry'), enrichBookMetadata: () => calls.push('enrich'),
    captureBook: () => calls.push('capture'), addRecognizedBook: () => calls.push('save') };
  const window = { AndroidBookSource: native, LIB_CONFIG: { lang }, setTimeout: fn => timers.push(fn) };
  const context = { window, document, console, Uint8Array, TextDecoder,
    fetch: async () => ({ json: async () => ({ books: catalog }) }),
    atob: s => Buffer.from(s, 'base64').toString('binary'),
    alert: () => assert.fail('scan errors must persist in context'), MutationObserver: class { observe() {} } };
  for (const name of ['android-settings.js', 'android-scan-review-editor.js', 'android-metadata-diagnostics.js']) {
    vm.runInNewContext(fs.readFileSync(path.join(__dirname, '..', name), 'utf8'), context);
  }
  const payload = result => Buffer.from(JSON.stringify(result)).toString('base64');
  return { window, calls, elements, timers, payload,
    status: (stage, id = 1) => window.__bookScanStatus(stage, null, id),
    result: (result, error, id = 1) => window.__bookScanResult(result && payload(result), error, id, true),
    busy: () => elements.get('android-book-busy'), error: () => elements.get('android-book-scan-error') };
}

test('delayed server recognition stays visible through enrichment and opens editable review without saving', () => {
  const ui = harness();
  ui.status('preparing');
  assert.ok(ui.busy());
  ui.status('recognizing');
  ui.timers.forEach(fn => fn());
  assert.ok(ui.busy());
  assert.match(ui.busy().html, /selected model/);
  assert.doesNotMatch(ui.busy().html, /locally|Local AI|\d+%/);
  ui.status('enriching');
  assert.match(ui.busy().html, /metadata/i);
  ui.result({ title: 'Synthetic book', author: 'Test Author', _metadata_sources: ['fixture'], summary: 'Test', main_idea: 'Test' });
  assert.equal(ui.busy(), undefined);
  assert.ok(ui.elements.get('scan-edit-title'));
  assert.deepEqual(ui.calls, []);
});

test('failures and invalid results persist until retry or return to capture', () => {
  for (const error of ['Server unavailable. Check Android LLM Service.', 'Inference timed out. Try again.', 'Service disconnected.', 'Authorize Personal Library.', null]) {
    const ui = harness('de');
    ui.status('recognizing');
    ui.result(null, error);
    assert.equal(ui.busy(), undefined);
    assert.ok(ui.error());
    ui.timers.forEach(fn => fn());
    assert.ok(ui.error());
    ui.elements.get('android-scan-retry').onclick();
    assert.deepEqual(ui.calls, ['retry']);
    assert.ok(ui.busy());
  }
  const ui = harness();
  ui.status('recognizing');
  ui.result(null, 'Server failure');
  ui.elements.get('android-scan-return').onclick();
  assert.equal(ui.error(), undefined);
  assert.deepEqual(ui.calls, ['cancel', 'capture']);
});

test('cancelled and older callbacks cannot replace a newer scan or trigger metadata retries', () => {
  const ui = harness();
  ui.status('recognizing', 1);
  ui.elements.get('android-scan-cancel').onclick();
  assert.equal(ui.busy(), undefined);
  ui.status('enriching', 1);
  ui.result({ title: 'Late result' }, null, 1);
  assert.equal(ui.busy(), undefined);
  assert.equal(ui.elements.get('android-book-review'), undefined);
  ui.status('recognizing', 2);
  ui.result(null, 'Old failure', 1);
  ui.window.__bookMetadataResult(ui.payload({ title: 'Split Title', author: 'Author', _metadata_sources: [] }), null, 1);
  assert.ok(ui.busy());
  assert.equal(ui.error(), undefined);
  assert.deepEqual(ui.calls, ['cancel']);
});

test('local scanning and identity confirmation retain the existing review flow', () => {
  const ui = harness();
  ui.status('recognizing');
  ui.window.__bookIdentityResult(ui.payload({ title: 'Synthetic', author: 'Test' }), null, 1);
  assert.equal(ui.busy(), undefined);
  ui.elements.get('android-identity-title').value = 'Synthetic';
  ui.elements.get('android-identity-author').value = 'Test';
  ui.elements.get('android-search-metadata').onclick();
  assert.ok(ui.busy());
  assert.deepEqual(ui.calls, ['enrich']);
  ui.status('enriching', 2);
  ui.window.__bookMetadataResult(ui.payload({ title: 'Synthetic', author: 'Test', _metadata_sources: ['fixture'], summary: 'Test', main_idea: 'Test' }), null, 2);
  assert.equal(ui.busy(), undefined);
  assert.ok(ui.elements.get('scan-edit-add'));
  assert.deepEqual(ui.calls, ['enrich']);
});


test('metadata diagnostics do not reveal private URLs or response details', () => {
  const ui = harness();
  ui.status('recognizing');
  ui.result({ title: 'Synthetic', author: 'Test', _metadata_sources: [],
    _metadata_diagnostics: { open_library: 'https://example.invalid/?title=private-title&token=secret' } });
  const diagnostic = ui.elements.get('android-metadata-diagnostics');
  assert.ok(diagnostic);
  assert.doesNotMatch(diagnostic.html, /private-title|secret|example.invalid/);
  assert.ok(ui.elements.get('scan-edit-title'));
});


test('capture launch cannot schedule progress dismissal or submit a second active scan', () => {
  const ui = harness();
  const button = ui.elements.get('android-scan-book-button');
  button.click();
  assert.deepEqual(ui.calls, ['capture']);
  ui.status('recognizing');
  ui.timers.forEach(fn => fn());
  assert.ok(ui.busy());
  button.click();
  assert.deepEqual(ui.calls, ['capture']);
});

test('cancelling metadata enrichment resets automatic title retries before another book', () => {
  const ui = harness();
  ui.status('recognizing', 1);
  ui.window.__bookMetadataResult(ui.payload({ title: 'Split Title', author: 'Test', _metadata_sources: [] }), null, 1);
  assert.deepEqual(ui.calls, ['enrich']);
  ui.status('enriching', 2);
  ui.elements.get('android-scan-cancel').onclick();
  ui.status('recognizing', 3);
  ui.window.__bookMetadataResult(ui.payload({ title: 'Other Book', author: 'Test', _metadata_sources: [] }), null, 3);
  assert.deepEqual(ui.calls, ['enrich', 'cancel', 'enrich']);
  assert.ok(ui.busy());
});

for (const callback of ['__bookScanResult', '__bookMetadataResult']) {
  for (const failFirst of [false, true]) {
    test(`${callback}: duplicate merge clears the scan before reload${failFirst ? ' after retrying a failed save' : ''}`, async () => {
      const catalog = [{ title: 'Synthetic', author: 'Test', summary: '' }];
      const ui = harness('en', catalog);
      const native = ui.window.AndroidBookSource;
      let updateFails = failFirst;
      native.addRecognizedBook = () => {
        ui.calls.push('duplicate');
        return JSON.stringify({ ok: false, duplicate: true });
      };
      native.updateBookEntry = (index, json) => {
        ui.calls.push('update');
        if (updateFails) return JSON.stringify({ ok: false, error: 'Synthetic save failure' });
        catalog[index] = JSON.parse(json);
        return JSON.stringify({ ok: true });
      };
      native.reloadLibrary = () => ui.calls.push('reload');

      ui.status('recognizing');
      ui.window[callback](ui.payload({ title: 'Synthetic', author: 'Test', _metadata_sources: ['fixture'], summary: 'Sourced summary', main_idea: 'Fixture idea' }), null, 1, true);
      ui.elements.get('scan-edit-summary').value = 'Edited summary';
      await ui.elements.get('scan-edit-add').onclick();
      assert.ok(ui.elements.get('android-duplicate-field-merge'));
      assert.deepEqual(ui.calls, ['duplicate']);

      const save = ui.elements.get('dup-merge-save');
      if (failFirst) {
        await save.onclick();
        assert.deepEqual(ui.calls, ['duplicate', 'update']);
        assert.equal(ui.elements.get('dup-merge-error').style.display, 'block');
        assert.ok(ui.elements.get('android-book-review'));
        assert.ok(ui.elements.get('android-duplicate-field-merge'));
        assert.equal(catalog[0].summary, '');
        updateFails = false;
      }
      await save.onclick();
      assert.equal(catalog.length, 1);
      assert.equal(catalog[0].summary, 'Edited summary');
      assert.deepEqual(ui.calls, ['duplicate', ...(failFirst ? ['update'] : []), 'update', 'cancel', 'reload']);
      assert.equal(ui.elements.get('android-book-review'), undefined);
      assert.equal(ui.elements.get('android-duplicate-field-merge'), undefined);
    });
  }
}
