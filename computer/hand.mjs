#!/usr/bin/env node
// Lets an AI on this computer (Claude Code, Codex, T3 Code, anything that takes MCP servers) send jobs and files to hand on a phone.
//   node hand.mjs link     then paste the code from hand's settings, once
//   node hand.mjs          the MCP server, started by the AI's own app
// Needs node 22 or newer and nothing else. Everything is sealed with the code before it leaves this computer.
import { createCipheriv, createDecipheriv, createHash, randomBytes, randomUUID } from 'node:crypto';
import { mkdirSync, openSync, readFileSync, readSync, closeSync, statSync, writeFileSync, appendFileSync, existsSync } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { basename, dirname, join, resolve } from 'node:path';
import { createInterface } from 'node:readline';

const file = process.env.HAND_LINK || join(homedir(), '.config/hand/link');
const relay = process.env.HAND_RELAY || 'wss://hand.red9.me';
const PIECE = 512 * 1024, PATIENCE = 45_000; // some apps give up on a tool after a minute
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const hash = (what, key) => createHash('sha256').update(what).update(key).digest();

// ---- the line to the phone ----

let ws, key, away = false;
const open = new Map(); // id -> what to do with the answer

function seal(head, body) {
	const nonce = randomBytes(12), c = createCipheriv('aes-256-gcm', hash('seal', key), nonce);
	c.setAAD(Buffer.from('to phone'));
	return Buffer.concat([nonce, c.update(JSON.stringify(head) + '\n'), c.update(body ?? Buffer.alloc(0)), c.final(), c.getAuthTag()]);
}
function unseal(b) {
	const d = createDecipheriv('aes-256-gcm', hash('seal', key), b.subarray(0, 12));
	d.setAAD(Buffer.from('to computer')); d.setAuthTag(b.subarray(-16));
	const t = Buffer.concat([d.update(b.subarray(12, -16)), d.final()]), n = t.indexOf(10);
	return { ...JSON.parse(t.subarray(0, n)), body: t.subarray(n + 1) };
}

async function line() {
	if (ws?.readyState === 1) return ws;
	if (!existsSync(file)) throw new Error(`This computer is not linked yet. In hand on the phone: settings, your computer, link a computer. Then run: node ${process.argv[1]} link`);
	key = Buffer.from(readFileSync(file, 'utf8').trim(), 'base64url');
	const s = new WebSocket(`${relay}/${hash('room', key).toString('hex')}?as=computer`);
	s.binaryType = 'arraybuffer';
	s.onmessage = ({ data }) => {
		if (typeof data === 'string') { away = data === 'away'; return; }
		let m; try { m = unseal(Buffer.from(data)); } catch { return; }
		away = false; open.get(m.id)?.(m);
	};
	await new Promise((ok, no) => { s.onopen = ok; s.onerror = () => no(new Error('No connection to the relay. Is this computer online?')); });
	return (ws = s);
}

let quiet;
/** Sent again until it is answered. The phone does the same id only once. */
async function ask(head, body, wait = 30_000) {
	const id = randomUUID(), end = Date.now() + wait;
	clearTimeout(quiet);
	try {
		return await new Promise((ok, no) => {
			open.set(id, (m) => (m.error ? no(new Error(m.error)) : ok(m)));
			(async () => {
				let trouble;
				for (let pause = 3000; open.has(id) && Date.now() < end; pause = Math.min(pause * 1.5, 10_000)) {
					trouble = undefined;
					await line().then((s) => s.send(seal({ ...head, id, t: Date.now() }, body)), (e) => (trouble = e));
					if (trouble && !existsSync(file)) break;
					await sleep(Math.min(pause, Math.max(0, end - Date.now())));
				}
				no(trouble ?? new Error(away ? 'The phone is not reachable: it is off, offline, or hand is not running there.' : 'The phone did not answer in time.'));
			})();
		});
	} finally {
		open.delete(id);
		if (!open.size) { quiet = setTimeout(() => { ws?.close(); ws = undefined; }, 60_000); quiet.unref(); }
	}
}

async function send(path, job) {
	const size = statSync(path).size, name = basename(path), id = randomUUID(), fd = openSync(path, 'r');
	if (!size) throw new Error(`${name} is empty.`);
	try {
		for (let at = 0; ; at += PIECE) {
			const b = Buffer.alloc(Math.min(PIECE, size - at)); readSync(fd, b, 0, b.length, at);
			job.now = `sending ${name}, ${Math.round((at / size) * 100)}%`;
			const last = at + b.length >= size, r = await ask({ op: 'put', file: id, name, at, last }, b, 60_000);
			if (last) return r.path;
		}
	} finally { closeSync(fd); }
}

// ---- what the AI can call ----

const jobs = new Map();
async function follow(j) {
	try {
		if (!j.sent) {
			const paths = []; for (const f of j.files) paths.push(await send(f, j));
			j.now = 'handing it over'; await ask({ op: 'job', job: j.id, text: j.text, files: paths }); j.sent = true;
		}
		for (;;) {
			const r = await ask({ op: 'wait', job: j.id, sec: 20 }, undefined, 60_000);
			j.now = r.text; j.state = r.state;
			if (r.state !== 'working') break;
		}
	} catch (e) { j.state = 'failed'; j.now = e.message; }
}
async function report(j) {
	if (!j.going) j.going = follow(j).finally(() => (j.going = undefined));
	const over = await Promise.race([j.going.then(() => true), sleep(PATIENCE)]);
	const more = `Call hand_wait with job "${j.id}" to go on waiting.`;
	if (!over) return `Still working. ${j.now}\n${more}`;
	return { done: `Done. ${j.now}`, asks: `hand is waiting for the user, who has to answer on the phone itself: ${j.now}\n${more}`, waits: `hand is waiting for something slow: ${j.now}\n${more}`, stopped: `Stopped. ${j.now}`, failed: `It did not work: ${j.now}` }[j.state] ?? j.now;
}

const str = (description) => ({ type: 'string', description });
const tools = {
	tell_hand: {
		description: "Give a job to hand, the assistant on the user's phone. It uses any app there by itself: tapping, typing, reading, posting, messaging, calling. Say in plain words all it needs to know, with every name, message and caption word for word; it cannot see this conversation or this computer. Files are put on the phone first (pictures and videos in its gallery, others in Download/hand), so it can post or send them. Returns what came of it. Only for what the user asked for: posts and messages go out as them.",
		inputSchema: { type: 'object', properties: { job: str('The whole job in plain words.'), files: { type: 'array', items: { type: 'string' }, description: 'Full paths of files on this computer to send along.' } }, required: ['job'] },
		run: async ({ job, files = [] }) => {
			for (const f of files) if (!statSync(f, { throwIfNoEntry: false })?.isFile()) throw new Error(`No file at ${f}`);
			const h = await ask({ op: 'hi' });
			if (h.busy) throw new Error(`hand is busy: ${h.busy}. Try again when that is over, or ask the user.`);
			const j = { id: randomUUID().slice(0, 8), text: job, files: files.map((f) => resolve(f)), now: '' };
			jobs.set(j.id, j); return report(j);
		},
	},
	hand_wait: {
		description: 'Go on waiting for a job that hand is still working on.',
		inputSchema: { type: 'object', properties: { job: str('The job id.') }, required: ['job'] },
		run: ({ job }) => { if (!jobs.has(job)) jobs.set(job, { id: job, sent: true, now: '' }); return report(jobs.get(job)); },
	},
	hand_screen: {
		description: "See what is on the phone's screen right now, as a picture and as a list. Also tells if the phone is locked or hand is busy.",
		inputSchema: { type: 'object', properties: {} },
		run: async () => { const r = await ask({ op: 'see' }); return [{ type: 'text', text: r.text }, ...(r.body.length ? [{ type: 'image', data: r.body.toString('base64'), mimeType: 'image/jpeg' }] : [])]; },
	},
	hand_get_file: {
		description: "Copy a file from the phone to this computer. If you do not know its path, ask tell_hand for it first, such as \"what is the path of my newest screenshot\".",
		inputSchema: { type: 'object', properties: { path: str('Full path on the phone, such as /storage/emulated/0/Download/cv.pdf'), to: str('Where to put it on this computer. Without it, in the temporary folder.') }, required: ['path'] },
		run: async ({ path, to }) => {
			const out = resolve(to || join(tmpdir(), 'from-hand', basename(path)));
			if (existsSync(out)) throw new Error(`There is already a file at ${out}. Give another place in "to".`);
			mkdirSync(dirname(out), { recursive: true });
			for (let at = 0; ; ) { const r = await ask({ op: 'get', path, at }); appendFileSync(out, r.body); at += r.body.length; if (at >= r.size || !r.body.length) return `Saved at ${out} (${at} bytes).`; }
		},
	},
	hand_stop: { description: 'Stop whatever hand is doing on the phone, at once.', inputSchema: { type: 'object', properties: {} }, run: async () => { await ask({ op: 'stop' }); return 'Stopped.'; } },
};

async function answer({ id, method, params }) {
	if (id === undefined) return;
	const say = (o) => process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id, ...o }) + '\n');
	if (method === 'initialize') return say({ result: { protocolVersion: params?.protocolVersion ?? '2025-06-18', capabilities: { tools: {} }, serverInfo: { name: 'hand', version: '1' }, instructions: "hand is an assistant on the user's phone. When they say \"tell hand to ...\" or want something done on their phone, use tell_hand." } });
	if (method === 'ping') return say({ result: {} });
	if (method === 'tools/list') return say({ result: { tools: Object.entries(tools).map(([name, { run, ...t }]) => ({ name, ...t })) } });
	if (method !== 'tools/call' || !tools[params?.name]) return say({ error: { code: -32601, message: 'not known here' } });
	try { const r = await tools[params.name].run(params.arguments ?? {}); say({ result: { content: typeof r === 'string' ? [{ type: 'text', text: r }] : r } }); }
	catch (e) { say({ result: { content: [{ type: 'text', text: e.message }], isError: true } }); }
}

const input = createInterface({ input: process.stdin });
if (process.argv[2] === 'link') {
	process.stderr.write('Paste the code from hand and press enter: ');
	for await (const l of input) {
		const code = l.trim();
		if (!/^[\w-]{43}$/.test(code)) { process.stderr.write('That is not a code from hand. Try again: '); continue; }
		mkdirSync(dirname(file), { recursive: true }); writeFileSync(file, code + '\n', { mode: 0o600 });
		try { const h = await ask({ op: 'hi' }); console.error(`Linked with ${h.phone}.`); } catch (e) { console.error(`Saved, but: ${e.message}`); }
		process.exit();
	}
} else {
	input.on('line', (l) => { if (l.trim()) answer(JSON.parse(l)); });
	input.on('close', () => process.exit());
}
