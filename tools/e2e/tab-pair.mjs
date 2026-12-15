// Local observations only. Never connects outside the isolated harness.
import { createRequire } from 'node:module'
import { resolve } from 'node:path'
import { once } from 'node:events'
import { setTimeout as wait } from 'node:timers/promises'
const mineflayer = createRequire(import.meta.url)(resolve('.cache/tools/vitaminmcp/node_modules/mineflayer'))
const [port, version] = process.argv.slice(2)
if (!['25577', '25578', '25579'].includes(port)) throw Error('unexpected test port')
const bots = []
const observations = []
async function join(username) {
  const bot = mineflayer.createBot({host:'127.0.0.1', port:Number(port), version, username, auth:'offline'})
  bots.push(bot)
  const packets = []
  observations.push(packets)
  bot.on('error', err => console.error(err.message))
  bot.on('kicked', reason => console.error(reason))
  bot._client.on('packet', (data, meta) => {
    if (/^(teams|scoreboard_|player_info|player_remove|playerlist_header)/.test(meta.name))
      packets.push([meta.name, data])
  })
  await once(bot, 'spawn')
  return bot
}
const names = ['ViaZulu','ViaAlpha']
const stringify = obj => JSON.stringify(obj, (_,v) => typeof v === 'bigint' ? String(v) : v)
const timer = setTimeout(() => process.exit(3), 36000)
try {
  const first = await join(names[0])
  const second = await join(names[1])
  await wait(4600)
  const result = bots.map((bot,i) => {
    const teams = observations[i].filter(([k,d])=> k==='teams' && d.players?.some(n=>names.includes(n)))
    const order = names.map(n=>teams.findLast(([,d])=>d.players.includes(n))?.[1].team)
    const displays = names.map(n=>bot.players[n]?.displayName?.toString())
    console.log(stringify({user:bot.username,order,displays,tags:names.map(n=>[bot.teamMap[n]?.prefix?.toString(),bot.teamMap[n]?.suffix?.toString()]),
      packets:[...new Set(observations[i].map(p=>p[0]))]}))
    return {
      bothPresent:names.every(n=>bot.players[n]?.username===n),
      playerList:names.every((n,j)=>displays[j]?.includes('VP[' + n + ']PV')),
      prefixes:names.every(n=>bot.teamMap[n]?.prefix?.toString()==='VT[' && bot.teamMap[n]?.suffix?.toString()===']TV'),
      sorting:!!order[1] && order[1]<order[0],
      sidebar:!!bot.scoreboard.sidebar && bot.scoreboard.sidebar.items.length>0,
      header:observations[i].some(([k])=>k==='playerlist_header')
    }
  })
  second.quit()
  await wait(1800)
  const departed = !first.players[names[1]] && !!first.players[names[0]]
  console.log(stringify({result,departed}))
  process.exitCode = departed && result.every(r=>Object.values(r).every(Boolean)) ? 0 : 2
} catch (e) {
  console.error(e)
  process.exitCode = 1
} finally {
  clearTimeout(timer)
  for (const bot of bots) bot.quit()
  setTimeout(()=>process.exit(process.exitCode),500)
}
