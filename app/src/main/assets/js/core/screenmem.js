/* Where the viewer was: the place in a list they left, and the title they went into. */
import {isTvLayout} from './settings.js';
import {focusItem} from '../ui/tvnav.js';

export const screenMem = new Map();
/** One name for home (#538): the app starts at no hash at all, and Back comes home to "#/" - the place was kept under
    the one and looked for under the other, so coming back from the first title opened landed at the top. */
const norm = h => (!h || h === '#') ? '#/' : h;
export let memHash = norm(location.hash);
/** The last card the remote stood on, on this screen: a viewer who goes on through the menu (to Favourites, say) has
    the menu focused when the screen is left, and the card they were on is what Back should find again (#538). */
let lastCard = null;
addEventListener('focusin', e => { const c = e.target?.closest?.('.poster, .epcard, .chmain'); if(c) lastCard = c; });
/** The title the viewer went into, so that coming back out lands on it rather than at the top. */
export let lastOpened = null;

/** A title was opened from a list: coming back out lands on it, not at the top of the screen. */
export function noteOpened(hash, id){ lastOpened = {hash: norm(hash), id}; }
/** A screen changed its own address without going anywhere (a tab, by replaceState): where it is remembered moves with
    it, or coming back would look for the place under the address it had before (#508). */
export function noteHash(hash){ memHash = norm(hash); }
export function rememberScreen(){
  const card = document.activeElement?.closest?.('.poster, .epcard, .chmain') || (lastCard?.isConnected ? lastCard : null);
  const opened = lastOpened?.hash === memHash ? lastOpened.id : null;
  // the row it was in too: the same title can stand in two rows (the source wheel and a row below it)
  // a card is known by its id, or - a broadcaster's programme has none - by where it leads (#499)
  screenMem.set(memHash, {y: scrollY, id: card?.dataset.id || opened, href: card?.dataset.id ? '' : card?.getAttribute('href') || '',
    strip: card?.closest('.strip')?.id || ''});
  memHash = norm(location.hash);
  lastCard = null;
}
/** How long the title is looked for only in the row it was in, before anywhere on the screen will do:
    a row of several sources is drawn after FIRST_PAINT_MS (ui/rows.js), so a little more than that. */
const STRIP_WAIT_MS = 3000;
export function restoreScreen(){
  const mem = screenMem.get(norm(location.hash));
  if(!mem || (!mem.y && !mem.id && !mem.href)){ scrollTo(0, 0); return; }
  // The rows of a screen come back one answer at a time, and the one the viewer was on may be the last
  // of them - so the place is looked for until it is there (about ten seconds), and given up the moment
  // the viewer moves themselves.
  let tries = 0, stop = false;
  const t0 = performance.now();
  const cancel = () => { stop = true; };
  addEventListener('wheel', cancel, {once: true});
  addEventListener('touchstart', cancel, {once: true});
  addEventListener('keydown', cancel, {once: true});
  const check = () => {
    if(stop || !(mem.id || mem.href)) return;
    // in the row it was in first; anywhere on the screen only once that row has had time to arrive
    const sel = mem.id ? `.poster[data-id="${CSS.escape(mem.id)}"]` : `.poster[href="${CSS.escape(mem.href)}"]`;
    const anywhere = !mem.strip || performance.now() - t0 > STRIP_WAIT_MS;
    const el = (mem.strip && document.querySelector(`#${CSS.escape(mem.strip)} ${sel}`)) || (anywhere ? document.querySelector(sel) : null);
    if(el){ isTvLayout() ? focusItem(el) : el.scrollIntoView({block: 'center', behavior: 'smooth'}); stop = true; }
  };
  const tick = () => {
    check();
    if(stop) return;
    if(Math.abs(scrollY - mem.y) > 4 && document.documentElement.scrollHeight > mem.y) scrollTo(0, mem.y);
    if(++tries < 40) setTimeout(tick, 250);
  };
  tick();
  // …and the moment the title itself arrives, whenever that is: a row can take longer than any wait
  if(mem.id || mem.href){
    const watch = new MutationObserver(() => { check(); if(stop) watch.disconnect(); });
    watch.observe(document.getElementById('app'), {childList: true, subtree: true});
    setTimeout(() => watch.disconnect(), 20000);
  }
}
