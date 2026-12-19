/* Telegram (#533): the viewer's own channels as a source. Everything goes through the app (Telegram.kt):
   the page never sees the account, its keys or its chats - only the channels the viewer added and their
   videos. Not in a kids profile (natively too). */
import {nativeAsk} from '../core/bridge.js';
import {kidsOn} from './kids.js';

const A = () => window.BoothAndroid;
const json = (s, d) => { try{ return JSON.parse(s); }catch(e){ return d; } };

/** {state: off|signedOut|starting|qr|password|ready|error, qr, hint, signedIn}. "off": this build has no Telegram. */
export const tgState = () => A()?.tgState ? json(A().tgState(), {state: 'off'}) : {state: 'off'};
export const tgCan = () => !kidsOn() && tgState().state !== 'off';
export const tgLogin = () => A()?.tgLogin();
export const tgPassword = pw => A()?.tgPassword(pw);
export const tgLogout = () => A()?.tgLogout();
/** The channels the viewer added: [{id, title, link, on}]. */
export const tgChats = () => json(A()?.tgChats?.() || '[]', []);
export const tgAddChat = link => nativeAsk('t', 60000, id => A().tgAddChat(link, id)).then(s => json(s, null));
/** [how]: on | off | remove. */
export const tgSetChat = (id, how) => A()?.tgSetChat(String(id), how);
/** Reads what is new in the enabled channels (newest first, stopping at what is known); answers every item. */
export const tgScan = (deeper = false) => nativeAsk('t', 180000, id => A().tgScan(deeper, id)).then(s => json(s, []));
/** The enabled channels' indexed videos: [{chat, msg, name, caption, size, dur, w, h, uid, date, ct}]. */
export const tgItems = () => json(A()?.tgItems?.() || '[]', []);
export const tgPlay = (it, title = it.name) =>
  A()?.playTelegram(String(it.chat), String(it.msg), title, '', it.name, '{}', 0);

let listener = null;
/** One listener (the screen that shows the sign-in): told whenever the sign-in moves on. */
export const onTgState = fn => { listener = fn; };
window.boothTg = s => listener?.(json(s, {}));
