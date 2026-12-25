'use strict';
const fs = require('fs');
const vm = require('vm');
const script = fs.readFileSync(process.argv[2], 'utf8');
let passed = 0;
let failed = 0;
function check(name, value, extra) {
    if (value) {
        passed++;
        console.log('[PASS] ' + name);
    } else {
        failed++;
        console.log('[FAIL] ' + name + (extra ? '  ' + extra : ''));
    }
}
function count(calls, kind) {
    return calls.filter((item) => item[0] === kind).length;
}
function setup(origin, iframe, options) {
    options = options || {};
    const calls = [], listeners = new Map(), events = new Map();
    const env = {fetchImpl: () => Promise.reject(new Error('offline'))};
    const document = {addEventListener(type, fn) { events.set(type, fn); }};
    function Blob() { this.type = 'text/plain'; }
    function FileReader() { this.readAsDataURL = () => { this.result = 'data:text/plain;base64,eA=='; this.onload(); }; }
    const window = {
        URL: {createObjectURL: () => 'blob:demo', revokeObjectURL() {}},
        fetch: () => Promise.resolve(),
        addEventListener() {},
        setTimeout() { throw new Error('context should already be ready'); },
        requestAnimationFrame() {}, cancelAnimationFrame() {},
        SillyTavern: {getContext: () => ({chat: [{mes: '私密正文'}], eventTypes: {MESSAGE_RECEIVED: 'received'},
            eventSource: {on(name, fn) { listeners.set(name, fn); }}})},
        TavernKeep: {noteNetActivity: (...args) => calls.push(['net', ...args]),
            netIdle: (...args) => calls.push(['idle', ...args]),
            saveBlob: (...args) => calls.push(['blob', ...args]),
            replyReady: (...args) => calls.push(['reply', ...args])}
    };
    if (options.window) Object.assign(window, options.window);
    if (options.ReadableStream) window.ReadableStream = options.ReadableStream;
    if (options.TransformStream) window.TransformStream = options.TransformStream;
    window.top = iframe ? {} : window;
    const sandbox = {window, document, location: {origin}, Blob, FileReader,
        fetch: (...args) => env.fetchImpl(...args),
        console: {log() {}, error() {}}, setTimeout, clearTimeout, Date: options.Date || Date};
    vm.runInNewContext(script, sandbox);
    return {window, calls, events, listeners, Blob, env, sandbox,
        reinject() { vm.runInNewContext(script, sandbox); }};
}
function makeClock(start) {
    let value = start;
    function FakeDate() { throw new Error('FakeDate only supports Date.now'); }
    FakeDate.now = () => value;
    return {Date: FakeDate, advance(ms) { value += ms; }, now: () => value};
}

(async function main() {
    let s = setup('https://other.example.com', false);
    check('异步脚本落到外站时拒绝安装', !s.window.__tkHb && !s.window.__tkBlobHooked);
    s = setup('https://tavern.example.com', true);
    check('子框架不会取得认证 facade', !s.window.__tkHb && s.listeners.size === 0);
    s = setup('https://tavern.example.com', false);
    s.window.fetch('/api/chat');
    check('网络心跳携带真实页面凭证', s.calls[0][0] === 'net' && /^[a-f0-9]{64}$/.test(s.calls[0][1]));
    const token = s.calls[0][1];
    s.window.URL.createObjectURL(new s.Blob());
    s.events.get('click')({target: {closest: () => ({download: 'export.txt', href: 'blob:demo'})},
        preventDefault() {}, stopPropagation() {}});
    check('Blob 下载沿用认证闭包', JSON.stringify(s.calls[1]) === JSON.stringify(['blob', token, 'export.txt', 'text/plain', 'eA==']));
    s.listeners.get('received')(0, 'normal');
    check('回复提醒沿用同一页面凭证', JSON.stringify(s.calls[2]) === JSON.stringify(['reply', token, '1']));
    check('凭证与 facade 不暴露到 window', !Object.values(s.window).includes(token) && !('bridge' in s.window));
    check('保活脚本可正常执行', s.window.__tkHb === 1 && s.window.__tkRafHooked === 1 && s.window.__tkNetHooked === 1);

    // 下载钩子：只接管 blob:/data:，其余交还 DownloadListener。
    {
        function click(href, download) {
            const seen = {prevented: false};
            s.events.get('click')({target: {closest: () => ({download, href})},
                preventDefault() { seen.prevented = true; }, stopPropagation() { seen.prevented = true; }});
            return seen;
        }
        const tick = () => new Promise(resolve => setImmediate(resolve));
        const before = s.calls.length;
        check('http(s) 下载交还 WebView DownloadListener', !click('https://tavern.example.com/export.json', 'a.json').prevented);
        check('交还的下载不走 saveBlob', s.calls.length === before);
        s.env.fetchImpl = () => Promise.resolve({blob: () => Promise.resolve(new s.Blob())});
        check('data: 下载由钩子接管', click('data:text/plain;base64,eA==', 'inline.txt').prevented);
        await tick(); await tick();
        check('data: 下载经 saveBlob 落盘', JSON.stringify(s.calls[s.calls.length - 1])
            === JSON.stringify(['blob', token, 'inline.txt', 'text/plain', 'eA==']));
        let unhandled = 0;
        process.on('unhandledRejection', () => { unhandled++; });
        s.env.fetchImpl = () => Promise.reject(new Error('revoked'));
        click('blob:gone', 'gone.txt');
        await tick(); await tick();
        check('blob 回退 fetch 失败不产生未处理 rejection', unhandled === 0);
    }

    // 1. 长流式 fetch：旧实现只在 open 时 acquire 60 秒锁，流式超过 60 秒即掉锁。
    //    现在由原生 30 秒心跳触发 __tkHbPing 续锁，数据经过 TransformStream 也续锁，
    //    流结束（或消费方取消）时调用 netIdle。
    {
        const clock = makeClock(1000000);
        let source;
        const body = new ReadableStream({start(controller) { source = controller; }});
        const response = {body, headers: {get: () => 'text/event-stream'}};
        const net = setup('https://tavern.example.com', false, {
            Date: clock.Date, ReadableStream, TransformStream,
            window: {fetch: () => Promise.resolve(response)}
        });
        const pending = net.window.fetch('/api/backends/chat-completions/generate',
            {method: 'POST', body: '{"stream":true}'});
        check('fetch 发起即登记并续锁', count(net.calls, 'net') === 1 && count(net.calls, 'idle') === 0);
        const pageToken = net.calls[0][1];
        const resp = await pending;
        check('fetch 响应沿用同一页面凭证', resp === response && net.window.__tkNetHooked === 1);
        // ST 的流式路径：response.body.pipeThrough(eventStream)，随后读 eventStream.readable。
        const eventStream = new TransformStream();
        resp.body.pipeThrough(eventStream);
        const reader = eventStream.readable.getReader();
        clock.advance(60000);
        net.reinject();
        check('流式 60 秒时心跳续锁（旧实现此时已到期）', count(net.calls, 'net') >= 2 && count(net.calls, 'idle') === 0);
        clock.advance(90000);
        net.reinject();
        check('流式 150 秒仍在续锁', count(net.calls, 'net') >= 3 && count(net.calls, 'idle') === 0);
        const readPromise = reader.read();
        source.enqueue(new TextEncoder().encode('data: {"choices":[]}\n\n'));
        const first = await readPromise;
        check('SSE 数据正常通过', !first.done && first.value.byteLength > 0);
        clock.advance(30000);
        net.reinject();
        const netBeforeClose = count(net.calls, 'net');
        check('收到数据后心跳继续续锁', netBeforeClose >= 4);
        source.close();
        const done = await reader.read();
        check('流正常结束', done.done === true);
        check('流结束后立即 netIdle', count(net.calls, 'idle') === 1 && net.calls.find((c) => c[0] === 'idle')[1] === pageToken);
        clock.advance(60000);
        net.reinject();
        check('空闲后心跳不再续锁', count(net.calls, 'net') === netBeforeClose && count(net.calls, 'idle') === 1);
    }

    // 1b. 另外两种标准消费方式（for await 与 pipeTo）同样受跟踪。
    {
        const clock = makeClock(1100000);
        let source;
        const body = new ReadableStream({start(controller) { source = controller; }});
        const response = {body};
        const net = setup('https://tavern.example.com', false, {
            Date: clock.Date, ReadableStream, TransformStream,
            window: {fetch: () => Promise.resolve(response)}
        });
        const resp = await net.window.fetch('/api/chat', {method: 'POST', body: '{"stream":true}'});
        const iterator = resp.body[Symbol.asyncIterator]();
        const next = iterator.next();
        source.enqueue(new TextEncoder().encode('chunk-1'));
        const first = await next;
        check('for await 读取到数据', !first.done && first.value.byteLength === 7);
        clock.advance(70000);
        net.reinject();
        check('for await 流 70 秒仍续锁', count(net.calls, 'net') >= 2 && count(net.calls, 'idle') === 0);
        source.close();
        const end = await iterator.next();
        check('for await 流结束并 netIdle', end.done === true && count(net.calls, 'idle') === 1);
    }
    {
        const clock = makeClock(1200000);
        let source;
        const body = new ReadableStream({start(controller) { source = controller; }});
        const response = {body};
        const net = setup('https://tavern.example.com', false, {
            Date: clock.Date, ReadableStream, TransformStream,
            window: {fetch: () => Promise.resolve(response)}
        });
        const resp = await net.window.fetch('/api/chat', {method: 'POST', body: '{"stream":true}'});
        let written = 0;
        const sink = new WritableStream({write() { written++; }});
        const pipe = resp.body.pipeTo(sink);
        clock.advance(80000);
        net.reinject();
        check('pipeTo 流 80 秒仍续锁', count(net.calls, 'net') >= 2 && count(net.calls, 'idle') === 0);
        source.enqueue(new Uint8Array([1, 2, 3]));
        source.close();
        await pipe;
        check('pipeTo 完成并 netIdle', written === 1 && count(net.calls, 'idle') === 1);
    }

    // 2. 等待首字节超过 60 秒：请求仍处于 pending，不能被"未消费 5 分钟"兜底误杀；
    //    响应到达且没有 body 时立即 netIdle。
    {
        const clock = makeClock(2000000);
        let resolveFetch;
        const net = setup('https://tavern.example.com', false, {
            Date: clock.Date,
            window: {fetch: () => new Promise((resolve) => { resolveFetch = resolve; })}
        });
        const pending = net.window.fetch('/api/backends/chat-completions/generate', {method: 'POST', body: '{}'});
        check('等待响应前已续锁', count(net.calls, 'net') === 1);
        clock.advance(100000);
        net.reinject();
        check('等待首字节 100 秒仍续锁', count(net.calls, 'net') >= 2 && count(net.calls, 'idle') === 0);
        clock.advance(100000);
        net.reinject();
        check('等待首字节 200 秒仍续锁', count(net.calls, 'net') >= 3 && count(net.calls, 'idle') === 0);
        const netBeforeResponse = count(net.calls, 'net');
        resolveFetch({body: null});
        const resp = await pending;
        check('无 body 响应立即 netIdle', resp.body === null && count(net.calls, 'idle') === 1);
        clock.advance(60000);
        net.reinject();
        check('响应结束后心跳不再续锁', count(net.calls, 'net') === netBeforeResponse);
    }

    // 3. fetch 拒绝：请求失败也必须收尾，不能把唤醒锁永久挂在 active 上。
    {
        const clock = makeClock(3000000);
        const net = setup('https://tavern.example.com', false, {
            Date: clock.Date,
            window: {fetch: () => Promise.reject(new Error('offline'))}
        });
        const pending = net.window.fetch('/api/chat');
        check('fetch 失败前已续锁', count(net.calls, 'net') === 1);
        let rejected = false;
        try { await pending; } catch (e) { rejected = true; }
        check('fetch 拒绝原样透传并 netIdle', rejected && count(net.calls, 'idle') === 1);
        clock.advance(60000);
        net.reinject();
        check('失败后心跳不再续锁', count(net.calls, 'net') === 1);
    }

    // 4. 非流式响应：response.json() 等待超过 60 秒时仍保持 active，解析结束立即释放。
    {
        const clock = makeClock(4000000);
        let resolveJson;
        const response = {body: {}, json: () => new Promise((resolve) => { resolveJson = resolve; })};
        const net = setup('https://tavern.example.com', false, {
            Date: clock.Date,
            window: {fetch: () => Promise.resolve(response)}
        });
        const pending = net.window.fetch('/api/chat', {method: 'POST', body: '{}'});
        const resp = await pending;
        const jsonPromise = resp.json();
        check('json() 开始消费后仍 active', count(net.calls, 'idle') === 0);
        clock.advance(120000);
        net.reinject();
        check('json() 等待 120 秒仍续锁', count(net.calls, 'net') >= 2 && count(net.calls, 'idle') === 0);
        resolveJson({ok: true});
        const value = await jsonPromise;
        check('json() 结果原样返回并 netIdle', value.ok === true && count(net.calls, 'idle') === 1);
        const netAtEnd = count(net.calls, 'net');
        clock.advance(60000);
        net.reinject();
        check('json() 结束后心跳不再续锁', count(net.calls, 'net') === netAtEnd);
    }

    // 5. XHR：send 开始、progress 续锁、loadend 收尾。
    {
        const clock = makeClock(5000000);
        const instances = [];
        class FakeXHR {
            constructor() { this.handlers = {}; instances.push(this); }
            addEventListener(type, fn) { (this.handlers[type] = this.handlers[type] || []).push(fn); }
            send() { this.sent = true; }
            fire(type) { (this.handlers[type] || []).forEach((fn) => fn({type})); }
        }
        const net = setup('https://tavern.example.com', false, {
            Date: clock.Date, window: {XMLHttpRequest: FakeXHR}
        });
        const xhr = new net.window.XMLHttpRequest();
        xhr.send();
        check('XHR send 立即续锁', count(net.calls, 'net') === 1 && instances.length === 1);
        clock.advance(60000);
        net.reinject();
        check('XHR 等待 60 秒仍续锁', count(net.calls, 'net') >= 2 && count(net.calls, 'idle') === 0);
        xhr.fire('progress');
        clock.advance(20000);
        xhr.fire('progress');
        check('XHR progress 持续续锁', count(net.calls, 'net') >= 3 && count(net.calls, 'idle') === 0);
        xhr.fire('loadend');
        check('XHR loadend 后 netIdle', count(net.calls, 'idle') === 1);
        const netAtEnd = count(net.calls, 'net');
        clock.advance(60000);
        net.reinject();
        check('XHR 结束后心跳不再续锁', count(net.calls, 'net') === netAtEnd);
    }

    // 6. 未消费的响应体：5 分钟兜底释放，避免页面丢弃响应时唤醒锁一直挂着。
    {
        const clock = makeClock(6000000);
        const net = setup('https://tavern.example.com', false, {
            Date: clock.Date,
            window: {fetch: () => Promise.resolve({body: {}})}
        });
        await net.window.fetch('/api/chat');
        clock.advance(310000);
        net.reinject();
        check('未消费响应 5 分钟后兜底 netIdle', count(net.calls, 'idle') === 1);
    }

    console.log('PASSED: ' + passed + ' FAILED: ' + failed);
    process.exitCode = failed > 0 ? 1 : 0;
})().catch((e) => {
    console.error(e && e.stack ? e.stack : e);
    process.exitCode = 1;
});
