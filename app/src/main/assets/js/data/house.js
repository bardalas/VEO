/* The house (#521): the household's lights, boiler and gate, switched on the home network by the Android app (Tuya.kt).
   Their keys come from the household's account (the home-devices function, supabase/functions) and go straight to the
   app: the page keeps neither the keys nor the list, and sees only what there is to switch and how each thing stands.
   Every other household's account is turned away by the function, and its devices never show a house at all. */
import {store} from '../core/store.js';
import {accessToken, call, signedIn} from './account.js';

const A = () => window.BoothAndroid;
const ASKED = 'houseAsked';                 // a device key: when the account was last asked, and what it answered
const DAY = 864e5;

/** This app can switch things (the Android app: a browser or a television of another make cannot). */
export const houseCan = () => !!A()?.homeTiles;
/** What there is to switch, as the app lists it - in a kids profile, the lights alone. */
export function houseTiles(){
  try{ return JSON.parse(A()?.homeTiles?.() || '[]'); }catch(e){ return []; }
}

/* How each device stands, as the app hears it: {id, dps, error} per device, as each answers. */
const states = new Map();
const listeners = new Set();
export const houseState = id => states.get(id);
export function onHouse(fn){ listeners.add(fn); return () => listeners.delete(fn); }
window.boothHome = json => {
  let s;
  try{ s = JSON.parse(json); }catch(e){ return; }
  if(!s?.id) return;
  states.set(s.id, s);
  listeners.forEach(fn => { try{ fn(s); }catch(e){} });
};
/** Every device is asked how it stands (each answer comes to onHouse). */
export const houseRefresh = () => A()?.homeRefresh?.();
export const houseSet = (device, dp, value) => A()?.homeSet?.(device, dp, JSON.stringify(value));
export const housePress = (device, dp) => A()?.homePress?.(device, dp);

/**
 * Asks the household's account for its devices and hands them to the app. Not more than once a day after an answer
 * unless [force]d - and a week after the account said it has none (another household's). Answers what happened:
 * ok, none (nothing to ask with), signin, not (not this household), setup (the account's cloud is not set up), fail.
 */
export async function houseFetch(force = false){
  if(!houseCan()) return 'none';
  if(!signedIn()) return 'signin';
  const last = store.get(ASKED, null);
  if(!force && last && Date.now() - last.at < (last.said === 'not' ? 7 : 1) * DAY) return 'skip';
  const token = await accessToken();
  if(!token) return 'signin';
  let said = 'fail', data = null;
  try{
    data = await call('/functions/v1/home-devices', {method: 'POST', body: {}, token});
    said = Array.isArray(data?.devices) ? 'ok' : 'fail';
  }catch(e){ said = e.status === 403 ? 'not' : e.status === 503 ? 'setup' : e.status === 401 ? 'signin' : 'fail'; }
  // only an answer holds the next ask back: a failure (a box up before its Wi-Fi, a cloud not set up yet) is asked again
  // at the next start, not a day later - its menu entry would have stayed away all that day
  if(said === 'ok' || said === 'not') store.set(ASKED, {at: Date.now(), said});
  if(said === 'ok') A().homeSetup(JSON.stringify({devices: data.devices}));
  return said;
}
