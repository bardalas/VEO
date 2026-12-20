/* Telegram (#533): the viewer's own channels as a source. Everything goes through the app (Telegram.kt):
   the page never sees the account, its keys or its chats - only the channels the viewer chose (by link, or
   by putting them in a folder named VEO in Telegram itself) and their videos. Not in a kids profile
   (natively too).

   A video is a file with a name ("בלקספייס_ע2_פ1_1080P_ע"י_….mp4"). Its name says the title, the season and
   episode, the year and the quality; the title is looked up once (Wikidata in Hebrew, Cinemeta otherwise)
   and the answer kept on the device, so the video becomes a source of the title's own card - its page, its
   episodes, search, "continue watching" - like any add-on's stream. Nothing is read from Telegram at start
   but what the device already holds; the channels are read again at most every few hours. */
import {nativeAsk} from '../core/bridge.js';
import {getJSON} from '../core/dom.js';
import {capMap, store} from '../core/store.js';
import {setAvail} from './availability.js';
import {hasHebrew, hebrewSearch, heTitle} from './hebrew.js';
import {kidsOn} from './kids.js';

const A = () => window.BoothAndroid;
const json = (s, d) => { try{ return JSON.parse(s); }catch(e){ return d; } };

/* ---------- the app's side ---------- */
/** {state: off|signedOut|starting|qr|password|ready|error, qr, hint, signedIn}. "off": this build has no Telegram. */
export const tgState = () => A()?.tgState ? json(A().tgState(), {state: 'off'}) : {state: 'off'};
export const tgCan = () => !kidsOn() && tgState().state !== 'off';
export const tgLogin = () => A()?.tgLogin();
export const tgPassword = pw => A()?.tgPassword(pw);
export const tgLogout = () => { A()?.tgLogout(); items = []; byTitle = new Map(); };
/** The channels: [{id, title, link, on, folder}]. */
export const tgChats = () => json(A()?.tgChats?.() || '[]', []);
export const tgAddChat = link => nativeAsk('t', 60000, id => A().tgAddChat(link, id)).then(s => json(s, null));
/** [how]: on | off | remove. */
export const tgSetChat = (id, how) => A()?.tgSetChat(String(id), how);
/** Reads what is new in the enabled channels (newest first, stopping at what is known); answers every item. */
export async function tgScan(deeper = false){
  const list = json(await nativeAsk('t', 180000, id => A().tgScan(deeper, id)), []);
  store.set('tgScanAt', Date.now());
  setItems(list);
  resolve();
  return list;
}
/** Public channels matching [q] (Telegram's own search; channels only): [{id, title, username, members}]. */
export const tgSearch = q => nativeAsk('t', 30000, id => A().tgSearch(q, id)).then(s => json(s, []));
/** The enabled channels' indexed videos: [{chat, msg, name, caption, size, dur, w, h, uid, date, ct}]. */
export const tgItems = () => json(A()?.tgItems?.() || '[]', []);
export const tgPlay = (it, title = it.name) =>
  A()?.playTelegram(String(it.chat), String(it.msg), title, '', it.name, '{}', 0);

let listener = null;
/** One listener (the screen that shows the sign-in): told whenever the sign-in moves on. */
export const onTgState = fn => { listener = fn; };
window.boothTg = s => listener?.(json(s, {}));

/* ---------- a file's name, read ---------- */
const QUAL = /\b(2160|1080|720|480|360)\s*p\b|\b4k\b/i;
/** What a file's name (or its caption) says: {title, year, season, episode, q, dub}; null for a name that says nothing. */
export function parseName(it){
  const generic = n => !n || /^(img|vid|video|mov|pxl|dsc)[_\-\s]?\d/i.test(n) || /^\d+$/.test(n);
  let s = String(it.name || '').replace(/\.[a-z0-9]{2,4}$/i, '');
  if(generic(s)) s = String(it.caption || '').split('\n').find(l => l.trim()) || '';
  if(generic(s)) return null;
  s = s.replace(/[_.]+/g, ' ').replace(/\s*\(\d\)\s*$/, ' ');
  const q = (s.match(QUAL)?.[0] || '').toLowerCase().replace(/\s/g, '');
  const dub = /מדובב|dubbed/i.test(s);
  // the uploader's credit and anything after it ("הועלה ע"י …", "ע"י …"), links and handles
  s = s.replace(/(הועלה\s*)?ע["״'׳]י(\s.*)?$/, ' ').replace(/https?:\/\/\S+|t\.me\/\S+|@\w+/gi, ' ');
  let season, episode, m;
  if((m = s.match(/S(\d{1,2})\s?E(\d{1,3})(?!\d)/i))) [season, episode] = [+m[1], +m[2]];
  else if((m = s.match(/עונה\s*(\d{1,2})\D{0,3}פרק\s*(\d{1,3})/))) [season, episode] = [+m[1], +m[2]];
  else if((m = s.match(/(?:^|\s)ע\s*(\d{1,2})\s*[,\-]?\s*פ\s*(\d{1,3})(?=\s|$)/))) [season, episode] = [+m[1], +m[2]];
  else if((m = s.match(/פרק\s*(\d{1,3})/))) [season, episode] = [1, +m[1]];
  else if((m = s.match(/\bE(?:P|pisode)?\s*(\d{1,3})\b/i))) [season, episode] = [1, +m[1]];
  if(m) s = s.slice(0, m.index) + ' ' + s.slice(m.index + m[0].length);
  const year = +(s.match(/\b(19[3-9]\d|20[0-4]\d)\b/)?.[1] || 0) || undefined;
  if(year) s = s.replace(String(year), ' ');
  const title = s.replace(QUAL, ' ').replace(/\b(x26[45]|h ?26[45]|hevc|web(-?dl|rip)?|blu-?ray|[bh]d-?rip|dvd-?rip|br-?rip|hdtv|hd|aac|mp4|mkv|yify|yts|rarbg|bia2movies|\d{3}p)\b/gi, ' ')
    .replace(/^\s*(\S+\s){1,2}(סרטים|מדיה|הפקות)\s/, ' ').replace(/^\s*סרט ישראלי\s/, ' ')   // a channel's own name before the title
    .replace(/מדובב(ת|ים)?|מתורגמ(ת|ים)?|לצפייה ישירה|סרט מלא|הסרט|הסדרה|עונה\s*\d+|כתוביות|חדש!?|full movie/g, ' ')
    .replace(/[\[\](){}|•·:*"״!?\-–]+/g, ' ').replace(/[\u{1F000}-\u{1FFFF}\u{2600}-\u{27BF}]/gu, ' ').replace(/\s+/g, ' ').trim();
  if(title.length < 2) return null;
  return {title, year, season, episode, q, dub};
}
const keyOf = p => `${p.episode ? 'series' : 'movie'}|${p.title.toLowerCase()}${p.year ? '|' + p.year : ''}`;

/* ---------- a title, found ---------- */
/** key -> {id, type, name, poster, year} or {none: at}: what a name was found to be, kept on the device. */
let match = store.get('tgMatch', {});
const NONE_TTL = 7 * 864e5;           // a name nobody knew is asked again after a week (Wikidata grows)
async function find(p){
  const type = p.episode ? 'series' : 'movie';
  const pick = list => {
    const same = list.filter(m => m.type === type && /^tt\d+$/.test(m.id));
    const year = y => +(String(y || '').match(/\d{4}/)?.[0] || 0);
    return (p.year && same.find(m => Math.abs(year(m.releaseInfo || m.year) - p.year) <= 1)) || same[0];
  };
  let hit = null;
  if(hasHebrew(p.title)) hit = pick(await hebrewSearch(p.title).catch(() => []));
  if(!hit) hit = pick((await getJSON(`https://v3-cinemeta.strem.io/catalog/${type}/top/search=${encodeURIComponent(p.title)}.json`).catch(() => ({}))).metas || []);
  return hit ? {id: hit.id, type, name: hit.name, poster: hit.poster || `https://images.metahub.space/poster/medium/${hit.id}/img`,
    year: String(hit.releaseInfo || hit.year || '').slice(0, 4)} : {none: Date.now()};
}

/* ---------- the videos, by title ---------- */
let items = [];
/** "tt…" -> [{it, p}] */
let byTitle = new Map();
function setItems(list){ items = list.map(it => ({it, p: parseName(it)})).filter(x => x.p); index(); }
function index(){
  byTitle = new Map();
  for(const x of items){
    const m = match[keyOf(x.p)];
    if(!m?.id) continue;
    if(!byTitle.has(m.id)) byTitle.set(m.id, []);
    byTitle.get(m.id).push(x);
    setAvail(`${m.type}:${m.id}`, true, true);       // a title Telegram has is a title that plays
  }
}
let resolving = false;
/** Looks up the names not yet known, a few at a time; the answers are kept. */
async function resolve(){
  if(resolving) return;
  resolving = true;
  try{
    const todo = [...new Set(items.map(x => keyOf(x.p)))].filter(k => !match[k]?.id && !(match[k]?.none > Date.now() - NONE_TTL));
    const byKey = new Map(items.map(x => [keyOf(x.p), x.p]));
    for(let i = 0; i < todo.length; i += 3){
      await Promise.all(todo.slice(i, i + 3).map(async k => { match[k] = await find(byKey.get(k)); }));
      store.lazy('tgMatch', capMap(match, 3000));
      index();
    }
  }finally{ resolving = false; }
}

const SCAN_EVERY = 6 * 3600e3;
/** At start: what the device holds, the names still unknown looked up, and the channels read again if it has been a while. */
export function tgBoot(){
  if(!tgCan() || !tgState().signedIn) return;
  setItems(tgItems());
  resolve();
  if(Date.now() - store.get('tgScanAt', 0) > SCAN_EVERY) setTimeout(() => tgScan().catch(() => {}), 20000);
}

/* ---------- as an add-on: streams for a title's card, and a row of what is new ---------- */
const human = b => b >= 1073741824 ? (b / 1073741824).toFixed(1) + ' GB' : Math.round(b / 1048576) + ' MB';
/* ---------- a title nobody has: looked for in the channels by its name ----------
   The index holds each channel's newest videos only. A title's page that finds nothing asks the channels themselves for
   the title's name (Telegram's search, however far back) - once a title a session, and only from its page, never for a
   row of posters. What is found joins the index under that title when its name is that title's. */
const deepAsked = new Map();
const plain = s => String(s || '').toLowerCase().replace(/[^\p{L}\p{N}]+/gu, '');
async function tgDeep(type, id){
  const name = heTitle(id, '') || match[[...Object.keys(match)].find(k => match[k]?.id === id)]?.name || '';
  if(!name || !A()?.tgFind) return;
  if(!deepAsked.has(id)) deepAsked.set(id, nativeAsk('t', 60000, cb => A().tgFind(name, cb)).then(s => json(s, [])).catch(() => []));
  const found = await deepAsked.get(id), want = plain(name);
  let added = false;
  for(const it of found){
    const p = parseName(it);
    if(!p || (p.episode ? 'series' : 'movie') !== type) continue;
    const got = plain(p.title);
    if(!got || !(got === want || (want.length > 3 && (got.includes(want) || want.includes(got))))) continue;
    if(!match[keyOf(p)]?.id) match[keyOf(p)] = {id, type, name, poster: `https://images.metahub.space/poster/medium/${id}/img`, year: ''};
    if(!items.some(x => x.it.chat === it.chat && x.it.msg === it.msg)) items.push({it, p});
    added = true;
  }
  if(added){ store.lazy('tgMatch', capMap(match, 3000)); index(); }
}

/** The streams a title (or an episode, "tt…:season:episode") has in Telegram, in the shape every add-on's are. [deep]: from the
    title's own page - when the index has nothing, the channels are searched for it (tgDeep). */
async function tgStreams(type, videoId, deep){
  if(deep && !streamsOf(type, videoId).length) await tgDeep(type, videoId.split(':')[0]);
  return streamsOf(type, videoId);
}
function streamsOf(type, videoId){
  const [id, season, episode] = videoId.split(':');
  return (byTitle.get(id) || [])
    .filter(({p}) => type === 'movie' ? !p.episode : p.season === +season && p.episode === +episode)
    .sort((a, b) => b.it.date - a.it.date)
    .map(({it, p}) => ({name: 'Telegram', title: `${it.name}\n${it.ct} · ${human(it.size)}${p.dub ? ' · מדובב' : ''}`,
      tg: {chat: it.chat, msg: it.msg}, behaviorHints: {filename: it.name, videoSize: it.size}}));
}
/** "חדשים בטלגרם": the titles, newest video first. */
function tgCatalog(catId){
  const type = catId.split('.')[1];
  const seen = new Map();
  for(const x of [...items].sort((a, b) => b.it.date - a.it.date)){
    const m = match[keyOf(x.p)];
    if(m?.id && m.type === type && !seen.has(m.id)) seen.set(m.id, {id: m.id, type, name: heTitle(m.id, m.name), poster: m.poster, releaseInfo: m.year});
  }
  return Promise.resolve({metas: [...seen.values()].slice(0, 60)});
}
export const TG_ADDON = {url: 'local:telegram', base: 'local:telegram', local: tgCatalog, localStreams: tgStreams, src: '',
  manifest: {id: 'org.veo.telegram', name: 'Telegram', version: '1', resources: ['catalog', 'stream'], types: ['movie', 'series'],
    idPrefixes: ['tt'], catalogs: []}};
/** Whether Telegram has anything for the rows to show. */
export const tgHas = type => items.some(x => match[keyOf(x.p)]?.type === type);
