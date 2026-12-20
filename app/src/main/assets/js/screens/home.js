/* The home screen, and a category of it. */
import {esc} from '../core/dom.js';
import {isTvLayout} from '../core/settings.js';
import {addons} from '../data/addons.js';
import {CATEGORIES, CINEMETA_ID, SC_ID, catName, mergedRow, rowsFor, userCategories} from '../data/catalogs.js';
import {catalogName, genreName} from '../data/names.js';
import {heTitle} from '../data/hebrew.js';
import {KID_GENRES, kidsChild, kidsOn, kidsOwn} from '../data/kids.js';
import {GENRES, gridFrom, pageFilters, sortActive, sortBar, wireSortBar} from '../data/sort.js';
import {TG_ADDON, tgHas} from '../data/telegram.js';
import {TASTE_ADDON, becauseTitles, hasTaste} from '../data/taste.js';
import {TREND_ADDON} from '../data/trending.js';
import {dismissedContinue, latestPerTitle} from '../data/watch.js';
import {tr} from '../i18n.js';
import {originsFor} from '../ui/origins.js';
import {renderRows} from '../ui/rows.js';
import {libraryFrom} from './catalog.js';

export function viewGenres(){ viewHome(); }
export function viewGenre(g){
  pageFilters.set('genre', GENRES.includes(g) ? g : '');
  viewHome();
}

/* ---------- Movies, Series: the home of a type ----------
   Laid out the way the services people know lay it out: under the wheel, what is new, what everyone is
   watching, what is best, and a row per genre. The tabs over the wheel choose whose titles those are -
   everyone's (All), or one source's: then every row is that source's, picked from its catalogue (the
   newest of Netflix, the best of Netflix, Netflix's comedies). The broadcasters' programmes are not here:
   they have a section of their own, Shows (screens/broadcasters.js). The grid of every title of the type,
   with the filters, is one button away (screens/catalog.js). */
export const GENRE_ROWS = {
  movie: ['Family', 'Animation', 'Comedy', 'Action', 'Thriller', 'Documentary', 'Sci-Fi', 'Horror'],
  series: ['Drama', 'Comedy', 'Crime', 'Documentary', 'Animation', 'Sci-Fi', 'Mystery'],
};

/** A row of the recommendation engine (data/trending.js): [row] of [type] ('movie', 'series' or 'all'). */
const trend = (row, type, title) => ({a: TREND_ADDON, c: {type: type === 'all' ? 'movie' : type, id: `trend.${row}.${type}`}, title: tr(title), notype: true,
  // Netflix's top 10 is a list in its order, and the documentaries a subject of their own: both whole, whatever the rows above hold
  whole: row === 'nfxil' || row === 'docs'});

export function typeRows(type){
  const rows = [];
  const cm = addons.find(a => a.manifest.id === CINEMETA_ID);
  const cmCat = id => (cm?.manifest.catalogs || []).find(c => c.id === id && c.type === type);
  const top = cmCat('top'), best = cmCat('imdbRating');
  // the kids profile: what is popular and best for children, and the genres they watch - every row filtered (data/kids.js)
  // (a series is let in by the family genre, so what is popular among series is asked of the family ones)
  rows.push(...tasteRows(type));
  if(tgHas(type)) rows.push(tgRow(type));
  if(kidsChild()){
    if(top) rows.push({a: cm, c: top, extra: type === 'series' ? 'genre=Family' : undefined, title: tr('row.popular'), notype: true});
    if(best) rows.push({a: cm, c: best, extra: 'genre=Family', title: tr('row.best'), notype: true});
    if(top) for(const g of type === 'series' ? ['Animation'] : KID_GENRES) rows.push({a: cm, c: top, extra: `genre=${encodeURIComponent(g)}`, title: genreName(g), notype: true});
    return rows;
  }
  // what is new and interesting now, from every source (#442) - not "everything dated this year" and Cinemeta's slow list
  rows.push(trend('new', type, 'row.newHot'), trend('docs', type, 'row.docsHot'));
  if(type === 'series') rows.push(trend('rising', 'series', 'row.rising'));
  rows.push(trend('nfxil', type, 'row.nfxIL'));
  if(best) rows.push({a: cm, c: best, title: tr('row.best'), notype: true});
  rows.push(trend('ilnow', type, 'row.ilNow'));
  if(top) for(const g of GENRE_ROWS[type] || []) rows.push({a: cm, c: top, extra: `genre=${encodeURIComponent(g)}`, title: genreName(g), notype: true});
  return rows;
}

/** What is new in the viewer's Telegram channels (data/telegram.js), of [type]. */
const tgRow = type => ({a: TG_ADDON, c: {type, id: 'new.' + type}, title: tr(type === 'movie' ? 'row.tgMovies' : 'row.tgSeries'), notype: true});

/** What was left in the middle, of one type (or of every type) - in the kids profile, only what a child started. */
const unfinished = type => {
  // Progress is stored per video so resume and watched marks remain exact. The home row, however,
  // represents titles: one card for a series, whichever of its episodes was played last. A film watched to the
  // end is done, and drops from the row - but a series is not: finishing one episode says nothing about the
  // rest of it (the next one was never started), and dropping the row on that alone lost "the last thing I
  // watched" out of Continue Watching the moment it finished (#271). Only a fetch of every episode could say a
  // series itself is done, which the home row does not do.
  return latestPerTitle()
    .filter(x => (x.type === 'series' || !x.done) && !(x.metaId in dismissedContinue) && (!type || x.type === type) && !(kidsOn() && !kidsOwn(x.metaId)))
    .sort((x, y) => (y.at || 0) - (x.at || 0)).slice(0, 12);
};

/** What the profile's own taste suggests (data/taste.js): more like the last title it played, then what it
    may like, of [type] or of both. The row about one title comes first: a title is shown once a page, in
    the first row that has it, and the broader rows would otherwise have taken all of its titles. Rows of
    too few titles are left out, and there are none at all until something has been learnt. */
function tasteRows(type){
  if(!hasTaste()) return [];
  const rows = [], last = becauseTitles(type)[0];
  if(last) rows.push({a: TASTE_ADDON, c: {type: last.type === 'series' ? 'series' : 'movie', id: `because.${last.type}.${last.id}`},
    title: tr('row.because', {name: heTitle(last.id, last.name)}), notype: true, sparse: true});
  return [...rows, ...(type ? [type] : ['movie', 'series']).map(t => ({a: TASTE_ADDON, c: {type: t, id: 'foryou.' + t},
    title: tr(type ? 'row.forYou' : t === 'movie' ? 'row.forYouMovies' : 'row.forYouSeries'), notype: true, sparse: true}))];
}
/** The kids profile's home: cartoons and family films and series, what children watch on each service, and
    what they left in the middle. Every row is filtered for children on its way in (data/kids.js). */
function kidsHome(){
  const cm = addons.find(a => a.manifest.id === CINEMETA_ID);
  const cat = (type, id) => (cm?.manifest.catalogs || []).find(c => c.id === id && c.type === type);
  const rows = [
    [cat('movie', 'top'), 'genre=Animation', 'kids.row.animated'], [cat('movie', 'top'), 'genre=Family', 'kids.row.family'],
    [cat('series', 'top'), 'genre=Family', 'kids.row.series'], [cat('movie', 'imdbRating'), 'genre=Family', 'kids.row.best'],
    [cat('series', 'top'), 'genre=Animation', 'kids.row.cartoons'],
  ].filter(([c]) => c).map(([c, extra, t]) => ({a: cm, c, extra, title: tr(t), notype: true}));
  if(addons.some(a => a.manifest.id === SC_ID)) rows.push(mergedRow('movie', tr('kids.row.streamMovies'), svcIds('movie')), mergedRow('series', tr('kids.row.streamSeries'), svcIds('series')));
  renderRows([...tasteRows(), ...rows], {cont: unfinished()});
}

/** The streaming services listed that hold titles of [type]. */
const svcIds = type => originsFor(type).filter(o => o.svc).map(o => o.id);
export async function viewHome(){
  if(kidsChild()) return kidsHome();                   // a teenager's home is everyone's, filtered by age (data/kids.js)
  // what the engine finds new and interesting now (#442), the streaming services, then the first rows of every category
  const rows = [trend('hot', 'all', 'row.hotNow'), trend('new', 'all', 'row.newHot'), trend('nfxil', 'all', 'row.nfxIL'),
    trend('docs', 'all', 'row.docsHot'), trend('rising', 'series', 'row.rising')];
  if(addons.some(a => a.manifest.id === SC_ID)) rows.push(mergedRow('movie', tr('row.streamingMovies'), svcIds('movie')), mergedRow('series', tr('row.streamingSeries'), svcIds('series')));
  for(const cat of userCategories()){
    const r = rowsFor(cat);
    if(r.length) rows.push(...r.slice(0, 2).map(x => ({...x, title: cat.prefix ? `${catName(cat)} · ${x.title}` : x.title})));
  }
  rows.unshift(...tasteRows(), ...['movie', 'series'].filter(tgHas).map(tgRow));   // the profile's own suggestions first, under what it left unfinished; then Telegram's newest (#533)
  if(rows.length === tasteRows().length) for(const a of addons) for(const c of a.manifest.catalogs || []){
    if((c.extra||[]).some(e => e.isRequired) || (c.extraRequired||[]).length) continue;
    if(rows.length < 8) rows.push({a, c, title: catalogName(c.name) || c.id});
  }
  if(sortActive()) return gridFrom(rows, tr('cats.all'), viewHome);
  renderRows(isTvLayout() ? rows.slice(0, 10) : rows, {cont: unfinished(), top: `<div class="page pagehead">${sortBar()}</div>`});
  wireSortBar(viewHome);
}

export function viewCategory(id){
  const type = id === 'movies' ? 'movie' : id === 'series' ? 'series' : null;
  if(type) return viewType(type);
  const cat = CATEGORIES.find(c => c.id === id);
  if(!cat) return viewHome();
  const rows = rowsFor(cat);
  const name = catName(cat);
  const Redraw = () => viewCategory(id);
  if(sortActive()) return gridFrom(rows, name, Redraw);
  renderRows(isTvLayout() ? rows.slice(0, 12) : rows, {top: `<div class="page pagehead"><h1>${esc(name)}</h1>${sortBar()}</div>`});
  wireSortBar(Redraw);
}

/* ---------- Movies, Series: the wheel and the page ----------
   Filtering by service used to be a bar of tabs here too, the same choice "All Movies"/"All Series" already
   makes - the grid it opens filters by service on its own (data/catalog.js). One way to ask for it is enough
   (#288). */
/** How many rows a television draws of the page: they load only as they come near the screen. */
const TV_ROWS = 18;
export function viewType(type){
  const top = `<div class="page pagehead typehead"><h1>${esc(tr(type === 'movie' ? 'cats.movies' : 'cats.series'))}</h1>
    <div class="srctabs" role="tablist"><a class="libgo" href="#/all/${type}">${tr(type === 'movie' ? 'lib.movies' : 'lib.series')}</a></div></div>`;
  // the wheel: the engine's best of the type - not every source's list in turn, old Israeli catalogue included (#442)
  const rows = [trend('hot', type, 'row.featured'), ...typeRows(type)];
  renderRows(isTvLayout() ? rows.slice(0, TV_ROWS) : rows, {top, cont: unfinished(type), contAt: 1});
  document.querySelector('.libgo').onclick = () => libraryFrom(type);
}
