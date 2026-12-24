/* Motor del juego: corre DENTRO del celular anfitrión (sin servidor externo).
   Es la misma lógica de server.js, pero recibe y envía mensajes mediante un "transport":
   transport.send(connId, texto) y transport.kick(connId). */
(function () {
  'use strict';
  const MAG = 12, DMG = 25, HP_MAX = 100, RELOAD_MS = 1500, COOLDOWN_MS = 350;
  const STRICT_ID = false;  // true: solo hay impacto si se identifica el color del rival
  const RESPAWN_MS = 5000, INVULN_MS = 2000;
  const COLORS = [
    { key: 'red',     name: 'Rojo',     hex: '#ff3b30', hue: 0 },
    { key: 'blue',    name: 'Azul',     hex: '#1e6bff', hue: 225 },
    { key: 'green',   name: 'Verde',    hex: '#22c55e', hue: 125 },
    { key: 'yellow',  name: 'Amarillo', hex: '#facc15', hue: 55 },
    { key: 'magenta', name: 'Magenta',  hex: '#d946ef', hue: 300 },
    { key: 'cyan',    name: 'Cian',     hex: '#06b6d4', hue: 180 },
  ];
  const MAX_PLAYERS = COLORS.length;

  window.createGameHost = function (transport) {
    let nextId = 1;
    const players = new Map();   // id de jugador -> jugador
    const conns = new Map();     // id de conexión -> jugador (o null si aún no se une)
    const game = { phase: 'lobby', mode: 'ffa', minutes: 3, endsAt: 0, hostId: null };

    const alive = (p) => p.hp > 0;
    function send(p, obj) { try { transport.send(p.conn, JSON.stringify(obj)); } catch (e) {} }
    function broadcast(obj) { for (const p of players.values()) send(p, obj); }

    function freeColor() {
      const used = new Set([...players.values()].map((q) => q.colorIdx));
      for (let i = 0; i < COLORS.length; i++) if (!used.has(i)) return i;
      return -1;
    }
    function resetPlayer(p) {
      p.hp = HP_MAX; p.ammo = MAG; p.reloadUntil = 0; p.lastShot = 0; p.deadUntil = 0; p.invulnUntil = 0;
    }

    function snapshot(p) {
      const now = Date.now();
      const list = [...players.values()];
      const targets = [];
      if (game.phase === 'playing') {
        const seen = new Set();
        for (const q of list) {
          if (q === p || !alive(q)) continue;
          const c = COLORS[q.colorIdx];
          if (c && !seen.has(c.key)) { seen.add(c.key); targets.push({ key: c.key, hue: c.hue }); }
        }
      }
      const teamScore = [0, 0];
      for (const q of list) if (q.team === 0 || q.team === 1) teamScore[q.team] += q.kills;
      const c = COLORS[p.colorIdx];
      return {
        t: 'state',
        phase: game.phase, mode: game.mode, minutes: game.minutes,
        timeLeft: game.phase === 'playing' ? Math.max(0, Math.ceil((game.endsAt - now) / 1000)) : 0,
        hostId: game.hostId, teamScore, targets,
        you: {
          id: p.id, hp: p.hp, ammo: p.ammo, mag: MAG,
          reloading: now < p.reloadUntil, dead: p.hp <= 0,
          respawnIn: p.hp <= 0 ? Math.max(0, Math.ceil((p.deadUntil - now) / 1000)) : 0,
          team: p.team, color: c ? { name: c.name, hex: c.hex } : null,
        },
        players: list.map((q) => ({
          id: q.id, name: q.name,
          hex: COLORS[q.colorIdx] ? COLORS[q.colorIdx].hex : '#888888',
          team: q.team, kills: q.kills, deaths: q.deaths, alive: alive(q),
        })),
      };
    }
    function pushState() { for (const p of players.values()) send(p, snapshot(p)); }

    function startGame() {
      const list = [...players.values()];
      if (list.length < 2) return 'Se necesitan al menos 2 jugadores';
      list.forEach((p, i) => {
        p.team = game.mode === 'teams' ? i % 2 : -1;
        p.kills = 0; p.deaths = 0;
        resetPlayer(p);
      });
      game.phase = 'playing';
      game.endsAt = Date.now() + game.minutes * 60000;
      broadcast({ t: 'event', text: 'La partida comenzo' });
      return null;
    }
    function backToLobby() {
      game.phase = 'lobby';
      for (const p of players.values()) { p.team = -1; p.kills = 0; p.deaths = 0; resetPlayer(p); }
    }

    function shoot(p, hitPerson, targetKey) {
      if (game.phase !== 'playing' || !alive(p)) return;
      const now = Date.now();
      if (now < p.reloadUntil || now - p.lastShot < COOLDOWN_MS) return;
      if (p.ammo <= 0) { send(p, { t: 'dry' }); return; }
      p.lastShot = now;
      p.ammo--;
      if (p.ammo === 0) p.reloadUntil = now + RELOAD_MS;

      if (hitPerson) {
        const others = [...players.values()].filter((q) => q !== p && alive(q));
        const isEnemy = (q) => game.mode === 'ffa' || q.team !== p.team;
        let victim = null;
        const seen = targetKey && others.find((q) => COLORS[q.colorIdx] && COLORS[q.colorIdx].key === targetKey);
        if (seen) {
          if (!isEnemy(seen)) send(p, { t: 'event', text: 'Fuego amigo evitado' });
          else if (now >= seen.invulnUntil) victim = seen;
        } else if (!STRICT_ID) {
          const enemies = others.filter((q) => isEnemy(q) && now >= q.invulnUntil);
          if (enemies.length) victim = enemies[Math.floor(Math.random() * enemies.length)];
        }
        if (victim) {
          victim.hp = Math.max(0, victim.hp - DMG);
          let kill = false;
          if (victim.hp === 0) {
            kill = true;
            victim.deaths++; p.kills++;
            victim.deadUntil = now + RESPAWN_MS;
            broadcast({ t: 'event', text: p.name + ' eliminó a ' + victim.name });
          }
          send(p, { t: 'hit', kill });
          send(victim, { t: 'hurt', by: p.name });
        }
      }
      pushState();
    }

    const timer = setInterval(() => {
      const now = Date.now();
      for (const p of players.values()) {
        if (p.reloadUntil && now >= p.reloadUntil) { p.ammo = MAG; p.reloadUntil = 0; }
        if (p.hp <= 0 && now >= p.deadUntil) { p.hp = HP_MAX; p.ammo = MAG; p.invulnUntil = now + INVULN_MS; }
      }
      if (game.phase === 'playing' && now >= game.endsAt) {
        game.phase = 'ended';
        broadcast({ t: 'event', text: 'Fin de la partida' });
      }
      pushState();
    }, 500);

    function reject(connId, msg) {
      try { transport.send(connId, JSON.stringify({ t: 'error', msg })); } catch (e) {}
      try { transport.kick(connId); } catch (e) {}
    }

    return {
      open(connId) { conns.set(connId, null); },

      message(connId, raw) {
        let m;
        try { m = JSON.parse(raw); } catch (e) { return; }
        let me = conns.get(connId);
        if (me === undefined) return;

        if (!me) {
          if (m.t !== 'join') return;
          if (game.phase === 'playing') return reject(connId, 'Hay una partida en curso. Espera a que termine.');
          if (players.size >= MAX_PLAYERS) return reject(connId, 'La sala esta llena.');
          const name = String(m.name || '').trim().slice(0, 16) || 'Jugador' + nextId;
          me = { id: nextId++, conn: connId, name, team: -1, colorIdx: freeColor(), kills: 0, deaths: 0 };
          resetPlayer(me);
          players.set(me.id, me);
          conns.set(connId, me);
          if (!game.hostId || !players.has(game.hostId)) game.hostId = me.id;
          pushState();
          return;
        }

        const isHost = me.id === game.hostId;
        switch (m.t) {
          case 'config':
            if (isHost && game.phase !== 'playing') {
              if (m.mode === 'ffa' || m.mode === 'teams') game.mode = m.mode;
              const mins = parseInt(m.minutes, 10);
              if (mins >= 1 && mins <= 15) game.minutes = mins;
              pushState();
            }
            break;
          case 'start':
            if (isHost && game.phase !== 'playing') {
              const err = startGame();
              if (err) send(me, { t: 'event', text: err });
              pushState();
            }
            break;
          case 'lobby':
            if (isHost && game.phase === 'ended') { backToLobby(); pushState(); }
            break;
          case 'shoot':
            shoot(me, m.hit === true, typeof m.target === 'string' ? m.target : null);
            break;
          case 'reload':
            if (game.phase === 'playing' && alive(me) && me.ammo < MAG && Date.now() >= me.reloadUntil) {
              me.reloadUntil = Date.now() + RELOAD_MS;
              pushState();
            }
            break;
        }
      },

      close(connId) {
        const me = conns.get(connId);
        conns.delete(connId);
        if (!me) return;
        players.delete(me.id);
        if (game.hostId === me.id) {
          const first = players.values().next().value;
          game.hostId = first ? first.id : null;
        }
        if (players.size === 0) backToLobby();
        pushState();
      },

      size() { return players.size; },

      stop() { clearInterval(timer); players.clear(); conns.clear(); },
    };
  };
})();
