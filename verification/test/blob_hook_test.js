'use strict';
const fs = require('fs');
const vm = require('vm');
const src = fs.readFileSync(process.argv[2], 'utf8');
let pass = 0, fail = 0;
function ck(name, ok) {
    if (ok) { pass++; console.log('  [PASS] ' + name); }
    else { fail++; console.log('  [FAIL] ' + name); }
}

function env() {
    const calls = [];
    const listeners = {};
    function A(href, name, hasAttr) {
        this.href = href;
        this.download = name;
        this._attr = hasAttr;
        this.nativeClicks = 0;
    }
    A.prototype.hasAttribute = function (n) { return n === 'download' ? !!this._attr : false; };
    A.prototype.getAttribute = function (n) {
        return n === 'download' && this._attr ? String(this.download || '') : null;
    };
    A.prototype.tagName = 'A';
    A.prototype.click = function () { this.nativeClicks++; };
    const bridge = { saveBlob: (...a) => calls.push(a) };
    const window = {
        URL: { createObjectURL: () => 'blob:x', revokeObjectURL() {} },
        HTMLAnchorElement: A,
        fetch: () => Promise.resolve({ blob: () => Promise.resolve({ type: 'text/plain', size: 2 }) }),
        TavernKeep: bridge,
    };
    function Blob() { this.type = 'application/json'; }
    function FileReader() {
        this.readAsDataURL = () => {
            this.result = 'data:application/json;base64,eA==';
            this.onload();
        };
    }
    const document = { addEventListener: (t, f) => { listeners[t] = f; } };
    vm.runInNewContext(src, { window, document, Blob, FileReader, console, Date, bridge,
        HTMLAnchorElement: A });
    return { window, calls, listeners, A, Blob };
}

console.log('--- 游离节点 a.click() ---');
let e = env();
let a = new e.A('blob:x', 'cfg.json', true);
e.window.URL.createObjectURL(new e.Blob());
a.click();
ck('拦截并保存', e.calls.length === 1 && e.calls[0][0] === 'cfg.json'
    && e.calls[0][1] === 'application/json' && e.calls[0][2] === 'eA==');
ck('原生 click 未执行', a.nativeClicks === 0);

console.log('--- download 为空串（属性存在）---');
e = env();
a = new e.A('blob:x', '', true);
e.window.URL.createObjectURL(new e.Blob());
a.click();
ck('仍拦截', e.calls.length === 1);
ck('文件名补扩展名', /^tavernium-\d+\.json$/.test(e.calls[0][0]));

console.log('--- 没有 download 属性 ---');
e = env();
a = new e.A('blob:x', undefined, false);
a.click();
ck('不拦截', e.calls.length === 0 && a.nativeClicks === 1);

console.log('--- 非 blob 链接 ---');
e = env();
a = new e.A('https://x/y.json', 'y.json', true);
a.click();
ck('不拦截', e.calls.length === 0 && a.nativeClicks === 1);

console.log('--- 手点（capture + composedPath）---');
e = env();
const host = { tagName: 'DIV' };
const inner = new e.A('blob:x', 'shadow.txt', true);
e.window.URL.createObjectURL(new e.Blob());
const clickFn = e.listeners['click'];
let prevented = 0;
ck('有 capture 监听', typeof clickFn === 'function');
clickFn({ composedPath: () => [inner, host], target: host,
    preventDefault() { prevented++; }, stopPropagation() {} });
ck('composedPath 找到 a 并保存', e.calls.length === 1 && e.calls[0][0] === 'shadow.txt');
ck('阻止默认行为', prevented === 1);

console.log('');
console.log('PASSED: ' + pass + ' FAILED: ' + fail);
process.exit(fail ? 1 : 0);
