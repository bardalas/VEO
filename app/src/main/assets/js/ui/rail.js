/* The menu down the side: which entry is lit, and - on a phone - opening and closing it. */
import {$} from '../core/dom.js';
import {houseTiles} from '../data/house.js';

/* A wide screen keeps the menu as a column beside the page; a phone keeps it off-screen until it is
   asked for. `body.railed` says which of the two the remote is dealing with (js/ui/tvnav.js). */
export const RAIL_MQ = matchMedia('(min-width: 900px)');
const paintRailed = () => document.body.classList.toggle('railed', RAIL_MQ.matches);
RAIL_MQ.addEventListener?.('change', () => { paintRailed(); openRail(false); });
paintRailed();

/** Open or close the phone's drawer. On a wide screen the menu is always there and this does nothing. */
export function openRail(on){
  document.body.classList.toggle('railopen', on);
  $('#railbtn')?.setAttribute('aria-expanded', String(on));
  const scrim = $('#scrim');
  if(scrim) scrim.hidden = !on;
}
$('#railbtn')?.addEventListener('click', () => openRail(!document.body.classList.contains('railopen')));
$('#scrim')?.addEventListener('click', () => openRail(false));
$('#rail')?.addEventListener('click', e => { if(e.target.closest('a')) openRail(false); });   // going somewhere closes it
addEventListener('hashchange', () => openRail(false));
addEventListener('keydown', e => { if(e.key === 'Escape') openRail(false); });
/* A menu that opens over the page hides the very thing the viewer is looking at, so opening it moves
   the page aside instead. The rows re-centre themselves once the page has finished moving.
   Whether the menu is open is ONE state - body.railwide - worked out in ONE place from what is true now: the
   focus is inside it, or a mouse (a pointer, an air remote) moved over it a moment ago. The stylesheet reads only
   that class. A pointer that merely stays where it was left - after a tap, after a click that took a title away - is
   not "in" the menu, and focus that has gone elsewhere is not either; the state is recomputed at every change
   that could matter (focus, pointer, screen, key, something in the menu added or removed). */
const rail = $('#rail');
const POINTER_MS = 1200;
let pointerOver = false, lastMove = 0, idle = 0, queued = 0;
const wanted = () => !!rail?.contains(document.activeElement) || (pointerOver && performance.now() - lastMove < POINTER_MS);
const apply = () => {
  const on = RAIL_MQ.matches && wanted();
  if(document.body.classList.contains('railwide') === on) return;
  document.body.classList.toggle('railwide', on);
  setTimeout(() => dispatchEvent(new Event('resize')), 400);
};
const recheck = () => { clearTimeout(queued); queued = setTimeout(apply, 30); };      // after the focus has settled where it is going
rail?.addEventListener('pointermove', e => {
  if(e.pointerType === 'touch') return;                        // a finger is not hovering: its focus says when it is in
  pointerOver = true; lastMove = performance.now(); apply();
  clearTimeout(idle); idle = setTimeout(recheck, POINTER_MS + 50);
});
rail?.addEventListener('pointerleave', () => { pointerOver = false; recheck(); });
addEventListener('focusin', recheck);
addEventListener('focusout', recheck);
addEventListener('hashchange', recheck);
addEventListener('keydown', recheck, true);
RAIL_MQ.addEventListener?.('change', recheck);
if(rail) new MutationObserver(recheck).observe(rail, {childList: true, subtree: true});

/* the mark beside the field: on a wide screen it opens the field, on a phone the whole menu */
$('#sf .ic')?.addEventListener('click', () => RAIL_MQ.matches ? $('#q').focus() : openRail(true));
/* Enter searches. A browser's own "press Enter in a field to send the form" is not something every
   WebView does, so the key is heard here instead. On the television the first OK only unlocks the
   field (js/ui/tvnav.js), and while it is locked this listener lets the key pass. */
$('#q')?.addEventListener('keydown', e => {
  // the press that unlocked the field (js/ui/tvnav.js armInput says so by preventing the key's default) is not a search
  if(e.key !== 'Enter' || e.defaultPrevented || $('#q').readOnly) return;
  e.preventDefault();
  $('#sf').requestSubmit ? $('#sf').requestSubmit() : $('#sf').dispatchEvent(new Event('submit'));
});

/**
 * Light the entry the screen belongs to. A screen that is not one of the five - a title, a search,
 * a broadcaster's page - passes nothing and keeps the entry it was opened from lit.
 */
export function markNav(active){
  if(!active) return;
  document.querySelectorAll('.nav a').forEach(x => x.classList.toggle('on', x.dataset.r === active));
}
/** The house's entry (#521): there once the household's devices are on this device. */
export function markHouse(){
  const a = document.querySelector('.nav a[data-r="house"]');
  if(a) a.hidden = !houseTiles().length;
}
