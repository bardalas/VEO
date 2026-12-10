/* The house (#521): a tile for every light, the boiler and the gate's buttons; OK switches. Each tile says how its device
   stands once the device has answered - the app asks them all on the home network as the screen opens. The gate is
   pressed twice, like everything here that cannot be taken back; a kids profile has the lights alone. The player has
   the same, over the picture, in its side menu (PlayerActivity.houseRows). */
import {$, esc} from '../core/dom.js';
import {guardView} from '../core/requests.js';
import {houseFetch, housePress, houseRefresh, houseSet, houseState, houseTiles, onHouse} from '../data/house.js';
import {kidsOn} from '../data/kids.js';
import {tr} from '../i18n.js';
import {markHouse} from '../ui/rail.js';

const svg = d => `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round">${d}</svg>`;
const BULB = svg('<path d="M9 18h6M10 21h4"/><path d="M12 3a6 6 0 0 0-3.6 10.8c.7.6 1.1 1.4 1.1 2.2V16h5v-.1c0-.8.4-1.6 1.1-2.2A6 6 0 0 0 12 3Z"/>');
const FLAME = svg('<path d="M12 21a6 6 0 0 0 6-6c0-3.5-2.5-5.5-3.5-8.5-.7 2-2 3-3 3.2C11.8 7.6 11 5.3 9 3c.3 3-3 5.5-3 10a6 6 0 0 0 6 8Z"/>');
const GATE = svg('<path d="M3 21V6M21 21V6M3 9h18M3 15h18M8 9v12M13 9v12M18 9v12"/>');

const shown = new Map();                   // "device:dp" -> the tile on screen
const busy = new Set();                    // being switched: the answer is awaited
const want = new Map();                    // the boiler: device -> the target being stepped, not yet sent
const sent = new Map();                    // the boiler: device -> the target sent, shown until the boiler reports
let sendTimer = 0, unlisten = null;

const keyOf = t => `${t.device}:${t.dp}`;
const dpsOf = t => houseState(t.device)?.dps || null;
const isOn = t => dpsOf(t)?.[t.dp];
const deg = (t, v) => v == null ? '…' : (t.scale ? (v / 10 ** t.scale).toFixed(1) : String(v)) + '°';
const target = t => want.get(t.device) ?? dpsOf(t)?.[t.setDp];

/** How a tile's device stands, in words: on, off, its water's heat - or why it is not answering. */
function say(t){
  const s = houseState(t.device);
  if(s?.error) return tr(s.error === 'key' ? 'house.key' : 'house.far');
  if(t.kind === 'press') return tr('house.press');
  const on = s?.dps?.[t.dp];
  if(busy.has(keyOf(t)) || on == null) return '…';
  const word = tr(on ? 'house.on' : 'house.off');
  return t.kind === 'heat' && t.nowDp ? `${word} · ${deg(t, s.dps[t.nowDp])}` : word;
}

const tile = t => `<button class="htile ${t.kind}" data-k="${esc(keyOf(t))}">
  <span class="hic" aria-hidden="true">${t.kind === 'heat' ? FLAME : t.kind === 'press' ? GATE : BULB}</span>
  <b dir="auto">${esc(t.name)}</b>${t.place ? `<small dir="auto">${esc(t.place)}</small>` : ''}<em class="hsay"></em></button>`;

/** The tiles of one device drawn again in place: the remote stays where it is. */
function redraw(id){
  for(const [k, t] of shown){
    if(t.device !== id) continue;
    const b = document.querySelector(`.htile[data-k="${CSS.escape(k)}"]`);
    if(!b) continue;
    const on = isOn(t) === true;
    b.classList.toggle('on', on && t.kind !== 'press');
    b.classList.toggle('far', !!houseState(t.device)?.error);
    if(t.kind !== 'press') b.setAttribute('aria-pressed', String(on));
    if(!b.classList.contains('arm')) b.querySelector('.hsay').textContent = say(t);
    const tgt = document.querySelector(`.hsteps[data-k="${CSS.escape(k)}"] .htarget`);
    if(tgt) tgt.textContent = deg(t, target(t));
  }
}

function toggle(t){
  if(busy.has(keyOf(t)) || houseState(t.device)?.error) return;
  const on = isOn(t);
  if(on == null) return;
  busy.add(keyOf(t));
  redraw(t.device);
  houseSet(t.device, t.dp, !on);
}

/** The gate: the first press asks for a second, within four seconds; the second presses its button. */
function press(b, t){
  if(houseState(t.device)?.error) return;
  const line = b.querySelector('.hsay');
  clearTimeout(b.armTimer);
  if(!b.classList.contains('arm')){
    b.classList.add('arm');
    line.textContent = tr('house.again');
    b.armTimer = setTimeout(() => { b.classList.remove('arm'); redraw(t.device); }, 4000);
    return;
  }
  b.classList.remove('arm');
  line.textContent = tr('house.sent');
  housePress(t.device, t.dp);
  b.armTimer = setTimeout(() => redraw(t.device), 3000);
}

/** The boiler's target: stepped as the buttons are pressed, and sent once they rest. */
function step(t, by){
  const now = target(t);
  if(now == null) return;
  want.set(t.device, Math.min(t.max > t.min ? t.max : Infinity, Math.max(t.min, now + by * (t.step || 1))));
  redraw(t.device);
  clearTimeout(sendTimer);
  sendTimer = setTimeout(() => {
    for(const [id, v] of want){
      const h = [...shown.values()].find(x => x.device === id && x.kind === 'heat');
      if(h && sent.get(id) !== v){ houseSet(id, h.setDp, v); sent.set(id, v); }
    }
  }, 800);
}

function paint(app, tiles){
  shown.clear();
  tiles.forEach(t => shown.set(keyOf(t), t));
  const heat = tiles.filter(t => t.kind === 'heat' && t.setDp);
  app.innerHTML = `<div class="page house"><h1>${esc(tr('house.title'))}</h1>
    <div class="housegrid">${tiles.map(tile).join('')}</div>
    ${heat.map(t => `<div class="hsteps" data-k="${esc(keyOf(t))}"><span dir="auto">${esc(t.name)} · ${esc(tr('house.target'))}</span>
      <button class="btn ghost" data-by="-1" aria-label="${esc(tr('house.cooler'))}">−</button><b class="htarget" dir="ltr"></b>
      <button class="btn ghost" data-by="1" aria-label="${esc(tr('house.warmer'))}">+</button></div>`).join('')}</div>`;
  app.querySelector('.housegrid').addEventListener('click', e => {
    const b = e.target.closest('.htile'), t = b && shown.get(b.dataset.k);
    if(!t) return;
    if(t.kind === 'press') press(b, t);
    else toggle(t);
  });
  app.querySelectorAll('.hsteps').forEach(row => row.addEventListener('click', e => {
    const b = e.target.closest('[data-by]'), t = shown.get(row.dataset.k);
    if(b && t) step(t, +b.dataset.by);
  }));
  new Set(tiles.map(t => t.device)).forEach(redraw);
  unlisten?.();
  unlisten = onHouse(s => {
    if(!app.querySelector('.housegrid')){ unlisten?.(); unlisten = null; return; }   // the viewer has gone elsewhere
    for(const t of shown.values()) if(t.device === s.id) busy.delete(keyOf(t));
    // the boiler answered: the target stepped is its own now - unless it was stepped again since it was sent
    if(sent.has(s.id)){ if(want.get(s.id) === sent.get(s.id)) want.delete(s.id); sent.delete(s.id); }
    redraw(s.id);
  });
}

export async function viewHouse(){
  const app = $('#app');
  let tiles = houseTiles();
  if(!tiles.length){
    // nothing on this device yet: the household's account is asked (and the app then asks the devices themselves)
    app.innerHTML = `<div class="page house"><h1>${esc(tr('house.title'))}</h1><p class="note">${esc(tr('house.asking'))}</p></div>`;
    const alive = guardView(app);
    const said = await houseFetch(true);
    if(!alive()) return;
    markHouse();
    tiles = houseTiles();
    if(!tiles.length){
      app.querySelector('.note').textContent = tr('house.why.' + (['signin', 'not', 'setup'].includes(said) ? said : 'fail'));
      return;
    }
    paint(app, kidsOn() ? tiles.filter(t => t.kind === 'light') : tiles);
    return;
  }
  paint(app, kidsOn() ? tiles.filter(t => t.kind === 'light') : tiles);
  houseRefresh();
}

