// The house's devices (#521): every light, socket, relay, thermostat and air conditioner of the household's Tuya account - its name, its
// local key and its data points - for the Android app to switch them on the home network itself (Tuya.kt). A local key
// switches a light, so only the household's own account gets them (`home_owners`); every other account, and a device
// that is not signed in, gets nothing. Tuya's Access ID and Secret are this function's secrets (TUYA_ACCESS_ID,
// TUYA_ACCESS_SECRET, and TUYA_ENDPOINT when the project is not in Central Europe), never in the repository or the app.
// The cloud is asked only here, once in a while: switching never passes through it.
// Deployed with verify_jwt off: this function does its own checking.
import { createClient } from 'npm:@supabase/supabase-js@2'

const cors = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Headers': 'authorization, x-client-info, apikey, content-type',
  'Content-Type': 'application/json',
}
const reply = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: cors })

/** the kinds the app shows: switches and lights (kg, dd, dj), sockets (cz, pc), relays (tdq), thermostats (wk), air conditioners (kt) */
const KINDS = new Set(['kg', 'dd', 'dj', 'cz', 'pc', 'tdq', 'wk', 'kt'])

const ID = Deno.env.get('TUYA_ACCESS_ID') ?? ''
const SECRET = Deno.env.get('TUYA_ACCESS_SECRET') ?? ''
const BASE = Deno.env.get('TUYA_ENDPOINT') ?? 'https://openapi.tuyaeu.com'

const enc = new TextEncoder()
const hex = (b: ArrayBuffer) => [...new Uint8Array(b)].map(x => x.toString(16).padStart(2, '0')).join('')
let signer: CryptoKey | null = null

/** A GET to Tuya's cloud, signed as its API asks: HMAC-SHA256 over the client, the token, the time, a nonce and the request. */
async function tuya(path: string, token = '') {
  signer ??= await crypto.subtle.importKey('raw', enc.encode(SECRET), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign'])
  const t = Date.now().toString(), nonce = crypto.randomUUID()
  const [p, q] = path.split('?')
  const url = q ? p + '?' + q.split('&').sort().join('&') : p
  const body = hex(await crypto.subtle.digest('SHA-256', enc.encode('')))
  const sign = hex(await crypto.subtle.sign('HMAC', signer, enc.encode(ID + token + t + nonce + ['GET', body, '', url].join('\n')))).toUpperCase()
  const headers: Record<string, string> = { client_id: ID, sign, t, nonce, sign_method: 'HMAC-SHA256' }
  if (token) headers.access_token = token
  const j = await (await fetch(BASE + url, { headers })).json()
  if (!j.success) throw new Error(`${p}: ${j.code} ${j.msg}`)
  return j.result
}

const parse = (v: unknown) => { try { return typeof v === 'string' ? JSON.parse(v) : (v ?? {}) } catch { return {} } }

Deno.serve(async (req) => {
  if (req.method === 'OPTIONS') return new Response('ok', { headers: cors })
  const admin = createClient(Deno.env.get('SUPABASE_URL')!, Deno.env.get('SUPABASE_SERVICE_ROLE_KEY')!,
    { auth: { persistSession: false, autoRefreshToken: false } })
  const token = (req.headers.get('Authorization') || '').replace(/^Bearer\s+/i, '')
  const user = token.startsWith('ey') ? (await admin.auth.getUser(token)).data?.user : null
  if (!user) return reply({ error: 'sign in' }, 401)
  const { data: owner } = await admin.from('home_owners').select('account_id').eq('account_id', user.id).maybeSingle()
  if (!owner) return reply({ error: 'not this household' }, 403)
  if (!ID || !SECRET) return reply({ error: 'not set up' }, 503)

  try {
    const at = (await tuya('/v1.0/token?grant_type=1')).access_token as string
    // every device of the accounts linked to the cloud project, a page at a time
    const all: any[] = []
    let last = ''
    for (let page = 0; page < 10; page++) {
      const r = await tuya('/v1.0/iot-01/associated-users/devices?size=100' + (last ? '&last_row_key=' + last : ''), at)
      all.push(...(r.devices || []))
      if (!r.has_more || !r.last_row_key) break
      last = r.last_row_key
    }
    const devices = []
    for (const d of all.filter(d => KINDS.has(d.category) && d.local_key)) {
      // the points by number (what the home network speaks), their limits, and the names given to a switch of several
      const [spec, props, names] = await Promise.all([
        tuya(`/v1.0/devices/${d.id}/specifications`, at).catch(() => null),
        tuya(`/v2.0/cloud/thing/${d.id}/shadow/properties`, at).then(r => r.properties || []).catch(() => []),
        tuya(`/v1.0/devices/${d.id}/multiple-names`, at).catch(() => []),
      ])
      const values = new Map<string, unknown>([...(spec?.status || []), ...(spec?.functions || [])].map((f: any) => [f.code, parse(f.values)]))
      const writable = new Set((spec?.functions || []).map((f: any) => f.code))
      devices.push({
        id: d.id, name: d.name, category: d.category, product: d.product_name, online: !!d.online, key: d.local_key,
        dps: props.filter((p: any) => Number.isInteger(p.dp_id))
          .map((p: any) => ({ code: p.code, dp: p.dp_id, type: p.type, rw: writable.has(p.code), values: values.get(p.code) ?? {} })),
        names: Object.fromEntries((Array.isArray(names) ? names : []).map((n: any) => [n.identifier, n.name])),
      })
    }
    return reply({ devices })
  } catch (e) {
    return reply({ error: String((e as Error).message || e) }, 502)
  }
})
