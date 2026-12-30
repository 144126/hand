// Passes messages between a phone and the computers linked to it. They are sealed before they get here (AES-256-GCM, the key never
// leaves the two ends), so this sees only sizes and times. Nothing is stored. A room is the hash of the key.
import { DurableObject } from 'cloudflare:workers';

export class Room extends DurableObject {
	fetch(req) {
		const as = new URL(req.url).searchParams.get('as') === 'phone' ? 'phone' : 'computer';
		const there = this.ctx.getWebSockets(as);
		if (as === 'phone') for (const old of there) old.close(4000, 'a newer line is open');
		else if (there.length >= 16) return new Response('too many computers', { status: 429 });
		const [theirs, ours] = Object.values(new WebSocketPair());
		this.ctx.acceptWebSocket(ours, [as]); // sleeps while nobody talks
		return new Response(null, { status: 101, webSocket: theirs });
	}
	webSocketMessage(ws, m) {
		if (typeof m === 'string') return;
		const computer = this.ctx.getTags(ws)[0] === 'computer';
		const to = this.ctx.getWebSockets(computer ? 'phone' : 'computer');
		for (const s of to) try { s.send(m); } catch {}
		if (computer && !to.length) ws.send('away');
	}
	webSocketClose(ws) { try { ws.close(); } catch {} }
}

export default {
	fetch(req, env) {
		const room = new URL(req.url).pathname.slice(1);
		if (!/^[0-9a-f]{64}$/.test(room) || req.headers.get('upgrade') !== 'websocket') return new Response('hand', { status: 404 });
		return env.ROOM.get(env.ROOM.idFromName(room)).fetch(req);
	},
};
