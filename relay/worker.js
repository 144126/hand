// Where a phone and the computers linked to it meet when they are not on the same wifi. What they say is sealed before it gets here
// (AES-256-GCM, the key never leaves the two ends): this sees sizes and times. A room is the hash of the key.
// The phone keeps no line open, a silent one dies within a minute anyway. It leaves its push address, the only thing stored here,
// and is woken through Google when a computer comes.
import { DurableObject } from 'cloudflare:workers';

const b64 = (b) => btoa(String.fromCharCode(...new Uint8Array(b))).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const PUSH = 'https://fcm.googleapis.com/';

/** An empty push, signed with our key as RFC 8292 wants it. It says nothing but "wake up". */
async function wake(address, jwk) {
	const text = (o) => b64(new TextEncoder().encode(JSON.stringify(o)));
	const head = `${text({ typ: 'JWT', alg: 'ES256' })}.${text({ aud: new URL(address).origin, exp: Math.floor(Date.now() / 1000) + 3600, sub: 'https://hand.red9.me' })}`;
	const key = await crypto.subtle.importKey('jwk', jwk, { name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign']);
	const sign = await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, key, new TextEncoder().encode(head));
	const raw = (s) => Uint8Array.from(atob(s.replace(/-/g, '+').replace(/_/g, '/')), (c) => c.charCodeAt(0));
	const k = b64(new Uint8Array([4, ...raw(jwk.x), ...raw(jwk.y)]));
	return fetch(address, { method: 'POST', headers: { TTL: '180', Urgency: 'high', 'Content-Length': '0', Authorization: `vapid t=${head}.${b64(sign)}, k=${k}` } });
}

export class Room extends DurableObject {
	async fetch(req) {
		const q = new URL(req.url).searchParams, as = q.get('as') === 'phone' ? 'phone' : 'computer';
		const there = this.ctx.getWebSockets(as);
		if (as === 'phone') for (const old of there) old.close(4000, 'a newer line is open');
		else if (there.length >= 16) return new Response('too many computers', { status: 429 });
		const [theirs, ours] = Object.values(new WebSocketPair());
		this.ctx.acceptWebSocket(ours, [as]);
		const others = this.ctx.getWebSockets(as === 'phone' ? 'computer' : 'phone');
		if (as === 'phone') { ours.send(others.length ? 'company' : 'alone'); this.tell(others, 'here'); }
		else if (others.length && !q.has('again')) { ours.send('here'); this.tell(others, 'company'); }
		else { // again: the phone seems to be here, but its line is dead
			const address = await this.ctx.storage.get('push');
			const r = address && (await wake(address, JSON.parse(this.env.VAPID)).catch((e) => ({ status: String(e) })));
			ours.send(r?.ok ? 'waking' : r ? `asleep ${r.status}` : 'away');
		}
		return new Response(null, { status: 101, webSocket: theirs });
	}
	tell(all, m) { for (const s of all) try { s.send(m); } catch {} }
	async webSocketMessage(ws, m) {
		const phone = this.ctx.getTags(ws)[0] === 'phone';
		if (typeof m !== 'string') return this.tell(this.ctx.getWebSockets(phone ? 'computer' : 'phone'), m);
		if (phone && m.startsWith('push ' + PUSH) && m.length < 600 && (await this.ctx.storage.get('push')) !== m.slice(5)) await this.ctx.storage.put('push', m.slice(5));
		if (phone && m === 'forget') await this.ctx.storage.deleteAll();
	}
	webSocketClose(ws) {
		try { ws.close(); } catch {}
		if (this.ctx.getTags(ws)[0] === 'computer' && !this.ctx.getWebSockets('computer').some((s) => s !== ws)) this.tell(this.ctx.getWebSockets('phone'), 'alone');
	}
}

export default {
	fetch(req, env) {
		const url = new URL(req.url), room = url.pathname.slice(1);
		if (req.headers.get('upgrade') === 'websocket' && /^[0-9a-f]{64}$/.test(room)) return env.ROOM.get(env.ROOM.idFromName(room)).fetch(req);
		if (url.pathname === '/') return Response.redirect('https://fdroid.red9.me/hand', 302);
		return env.ASSETS.fetch(req);
	},
};
