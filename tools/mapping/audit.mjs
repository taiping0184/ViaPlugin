// Run from the repository root, with the offline Paper bootstrap caches and JDK 25.
import { execFileSync } from 'node:child_process'
import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { createHash } from 'node:crypto'
import assert from 'node:assert/strict'
const [input, output] = process.argv.slice(2)
if (!input || !output) throw Error('audit.mjs coverage.json review.json')
const report = JSON.parse(readFileSync(input))
const pack = 'src/main/resources/mappings/'
const conflicts = JSON.parse(readFileSync(pack+'conflicts.json')).conflicts
const sha = path => createHash('sha256').update(readFileSync(path)).digest('hex')
const stats = {}
const add = key => { stats[key] = (stats[key] ?? 0) + 1 }
assert.deepEqual(report.summary.scanErrors, {})
assert.equal(report.pluginUsageTruncated, false)
assert.equal(report.summary.conflicts, conflicts.length)
const alias = []
for (const {key, byVersion: v} of conflicts) {
  const names = Object.values(v)
  assert.ok(new Set(names).size > 1, key)
  add(key.includes('#m:') ? 'method' : key.includes('#f:') ? 'field' : 'class')
  add('sources-' + names.length)
  if (v['1.21.9'] && v['1.21.10'] && v['1.21.9'] !== v['1.21.10']) alias.push(key)
}
assert.equal(alias.length, report.summary.tokenAliasConflicts)
const queue = new Map()
for (const entry of [...report.candidates, ...report.unsupported]) {
  assert.equal(entry.runtimeRule, false)
  add(entry.confidence + '-' + entry.category)
}
for (const row of report.pluginUsage) {
  const key = row.kind + ' ' + row.owner + '#' + row.name + row.descriptor
  const item = queue.get(key) ?? {key, plugins:[], projections:{}, peakSourceCount:0, decision:'REVIEW', execution:'UNTESTED'}
  if (!item.plugins.includes(row.plugin)) item.plugins.push(row.plugin)
  item.projections[row.sourceVersion] = (item.projections[row.sourceVersion] ?? 0) + row.referenceCount
  item.peakSourceCount = Math.max(...Object.values(item.projections))
  queue.set(key,item)
}
const ranking = [...queue.values()].sort((a,b) => b.plugins.length-a.plugins.length ||
  b.peakSourceCount-a.peakSourceCount || a.key.localeCompare(b.key,'en'))
const adapters = {}
for (const [site,n] of Object.entries(report.sitesByClass)) {
  const key = site.match(/\.reobf\.(v[\d_]+)\.|\.(Mapping[\d_]+)$/)
  const name = key?.[1] ?? key?.[2] ?? 'unclassified'
  adapters[name] = (adapters[name] ?? 0) + n
}
const reviewed = []
for (const v of ['1.21.8','1.21.9','1.21.10','1.21.11','26.1.2']) {
  const root = '.cache/paper-bootstrap-' + v
  const jar = root + '/versions/' + v + '/paper-' + v + '.jar'
  const type = ['1.21.11','26.1.2'].includes(v) ? 'Identifier' : 'ResourceLocation'
  if (v !== '26.1.2') {
    const tiny = readFileSync(root+'/META-INF/mappings/reobf.tiny','utf8')
    assert.ok(tiny.split(/\r?\n/).includes('c\tnet/minecraft/resources/'+type+'\tnet/minecraft/resources/MinecraftKey'))
  }
  const disassembly = execFileSync(join(process.env.JAVA_HOME,'bin','javap'),
    ['-p','-c','-s','-classpath',jar,'net.minecraft.resources.'+type], {encoding:'utf8'})
  const body = disassembly.split('boolean isValidNamespace(java.lang.String);')[1].split(/\r?\n\r?\n/)[0]
  assert.ok(body.includes('validNamespaceChar'))
  reviewed.push({v,jarSha256:sha(jar),type,explicitNamespaceExclusion:body.includes('// String ..'),
    namespaceCheck:body.trim().split(/\r?\n/).map(x=>x.trim())})
}
assert.notEqual(reviewed[0].explicitNamespaceExclusion,reviewed.at(-1).explicitNamespaceExclusion)
for (const item of ranking) if (item.key.includes('resources/MinecraftKey')) {
  item.decision = 'HOLD: namespace validation differs; no global alias'
}
writeFileSync(output, JSON.stringify({schema:'viaplugin-local-review/v1', metadataSha256:sha(pack+'metadata.json'),
  inputSha256:sha(input), summary:report.summary, stats, alias, adapters, ranking, reviewed,
  policy:'Review only. No runtime import. Ranking prioritizes plugin count then peak projected references per source. Execution must be established separately.'},null,2)+'\n')
