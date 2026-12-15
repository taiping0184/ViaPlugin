// ViaPlugin robot E2E client (mineflayer 4.39.1 / minecraft-data 3.120.0, protocol 775).
// Pure local Node.js; connects to the isolated test server on 127.0.0.1, logs in, sends chat
// and a plugin command, walks, places and breaks a block, and quits. The server-side bot-probe
// plugin records real server events as [VIAPLUGIN-PROBE] markers.
//
// Usage: node bot-e2e.mjs --port 25580 --username ViaBot --remember e2e-persist-1
import { createRequire } from 'node:module';
import path from 'node:path';

const require = createRequire(import.meta.url);
const mineflayerPath = process.env.VIAPLUGIN_MINEFLAYER_PATH
  || path.join(process.cwd(), '.cache', 'tools', 'vitaminmcp', 'node_modules', 'mineflayer');
const mineflayer = require(mineflayerPath);

function arg(name, def) {
  const idx = process.argv.indexOf('--' + name);
  return idx >= 0 && idx + 1 < process.argv.length ? process.argv[idx + 1] : def;
}
const port = parseInt(arg('port', '25580'), 10);
const username = arg('username', 'ViaBot');
const remember = arg('remember', 'e2e-persist-1');
const version = process.env.VIAPLUGIN_BOT_VERSION || '26.1.2';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

console.log(`BOT_START user=${username} port=${port} version=${version} mineflayer=${mineflayerPath}`);
const bot = mineflayer.createBot({
  host: '127.0.0.1',
  port,
  username,
  auth: 'offline',
  version,
});

let finished = false;
let started = false;

function fail(reason) {
  if (finished) return;
  finished = true;
  console.error('BOT_E2E_FAIL ' + (reason && reason.stack ? reason.stack : reason));
  try { bot.quit('fail'); } catch (_) { /* ignore */ }
  setTimeout(() => process.exit(1), 500);
}

bot.on('kicked', (reason) => { console.error('BOT_KICKED ' + JSON.stringify(reason)); });
bot.on('error', (err) => { console.error('BOT_ERROR ' + (err && err.stack ? err.stack : err)); });
bot.on('end', (reason) => {
  console.log('BOT_END ' + (reason || ''));
  if (!finished) {
    finished = true;
    console.error('BOT_E2E_FAIL ended before completion');
    process.exit(1);
  }
});

async function placeAndDig() {
  let lastError;
  const sites = [[3, 0], [3, 2], [2, 2], [4, 0], [-3, 0], [3, -2], [2, -2], [0, 3], [0, -3]];
  for (const [dx, dz] of sites) {
    const basePos = bot.entity.position.floored().offset(dx, -1, dz);
    const ref = bot.blockAt(basePos);
    if (!ref || ['air', 'water', 'lava', 'cave_air', 'void_air'].includes(ref.name)) continue;
    const target = basePos.offset(0, 1, 0);
    const existing = bot.blockAt(target);
    if (!existing || existing.name !== 'air') continue;
    // Never try to place inside the bot's own feet/body block.
    if (bot.entity.position.distanceTo(target.offset(0.5, 0, 0.5)) < 1.5) continue;
    const face = target.minus(ref.position);
    try {
      console.log('BOT_PLACE ref=' + ref.name + ' target=' + target);
      await bot.placeBlock(ref, face);
      await sleep(800);
      const placed = bot.blockAt(target);
      console.log('BOT_PLACED ' + (placed && placed.name) + ' at ' + target);
      if (placed && placed.name === 'dirt') {
        await bot.dig(placed);
        await sleep(800);
        console.log('BOT_DUG at ' + target);
        return;
      }
      lastError = new Error('expected dirt at ' + target + ' got ' + (placed && placed.name));
    } catch (e) {
      lastError = e;
      console.log('BOT_PLACE_RETRY ' + (e && e.message ? e.message : e));
    }
    await sleep(500);
  }
  throw lastError || new Error('no suitable placement site');
}

bot.once('spawn', async () => {
  if (started) return;
  started = true;
  try {
    console.log('BOT_SPAWNED at ' + bot.entity.position);
    await sleep(1200);
    bot.chat('bot-e2e-hello');
    await sleep(600);
    bot.chat('/botprobe give');
    await sleep(700);
    bot.chat('/botprobe remember ' + remember);
    await sleep(700);
    bot.chat('/botprobe ping');
    await sleep(700);

    // Walk forward for a real physics-driven movement.
    bot.setControlState('forward', true);
    await sleep(1300);
    bot.setControlState('forward', false);
    await sleep(600);
    console.log('BOT_MOVED to ' + bot.entity.position);

    // Place a dirt block on a solid reference block away from the bot's own body (plus a
    // retry over several candidate sites; placement inside the player's AABB is refused).
    bot.setQuickBarSlot(0);
    await sleep(400);
    await placeAndDig();

    await sleep(500);
    bot.chat('/botprobe done');
    await sleep(600);
    finished = true;
    console.log('BOT_E2E_DONE');
    bot.quit('done');
    setTimeout(() => process.exit(0), 600);
  } catch (e) {
    fail(e);
  }
});

setTimeout(() => { fail('timeout waiting for bot sequence'); }, 45000);
