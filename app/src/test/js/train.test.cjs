// Run after prepareWakeAssets. Uses the exact TensorFlow.js distribution bundled in the APK.
const assert = require('node:assert/strict')
const {readFileSync} = require('node:fs')
const {join} = require('node:path')
const {test} = require('node:test')
const vm = require('node:vm')
const tf = require('../../../build/generated/wakeAssets/wake/tf.min.js')

function makeSmallNegativePack(trainClips, valClips) {
  const ch = 96
  const all = [...trainClips, ...valClips]
  const min = new Float32Array(ch).fill(Infinity)
  const max = new Float32Array(ch).fill(-Infinity)
  let totalSteps = 0
  for (const c of all) {
    totalSteps += c.length / ch
    for (let i = 0; i < c.length; i++) {
      const k = i % ch
      if (c[i] < min[k]) min[k] = c[i]
      if (c[i] > max[k]) max[k] = c[i]
    }
  }
  const scale = new Float32Array(ch)
  for (let k = 0; k < ch; k++) scale[k] = (max[k] - min[k]) > 1e-6 ? (max[k] - min[k]) / 254 : 1
  const header = 16 + ch * 8 + all.length * 2
  const out = new Uint8Array(header + totalSteps * ch)
  const dv = new DataView(out.buffer)
  out[0] = 79; out[1] = 87; out[2] = 87; out[3] = 78 // OWWN
  dv.setUint16(4, 1, true)
  dv.setUint16(6, ch, true)
  dv.setUint32(8, trainClips.length, true)
  dv.setUint32(12, valClips.length, true)
  let off = 16
  for (let k = 0; k < ch; k++) { dv.setFloat32(off, scale[k], true); off += 4 }
  for (let k = 0; k < ch; k++) { dv.setFloat32(off, min[k], true); off += 4 }
  for (const c of all) { dv.setUint16(off, c.length / ch, true); off += 2 }
  for (const c of all) {
    for (let i = 0; i < c.length; i++) {
      const k = i % ch
      out[off++] = Math.max(0, Math.min(254, Math.round((c[i] - min[k]) / scale[k])))
    }
  }
  return out
}

async function train(speakers, householdSounds, similarPhrases, negatives) {
  const messages = []
  const self = {postMessage: data => messages.push(data)}
  const context = vm.createContext({
    self, atob, btoa, Float32Array, Uint8Array, Uint16Array, DataView,
    importScripts(path) {
      assert.equal(path, '/tf.min.js')
      context.tf = tf
    }
  })
  vm.runInContext(readFileSync(join(__dirname, '../../main/assets/wake/train.js'), 'utf8'), context)
  await self.onmessage({
    data: {speakers, householdSounds, similarPhrases, extractor: 'oww-0.5.1-24k-v1', negatives}
  })
  const result = messages.pop()
  assert.ok(result.model, 'expected trained model, got ' + JSON.stringify(result))
  assert.equal(messages.at(-1).progress, 100)
  return result
}

function decodeFloats(b64) {
  const buf = Buffer.from(b64, 'base64')
  return new Float32Array(buf.buffer, buf.byteOffset, buf.byteLength / 4)
}

// Mirrors Kotlin FamilyModel.score() bit-for-bit to verify exported weight layout.
function kotlinScore(model, features) {
  const center = decodeFloats(model.center)
  const scale = decodeFloats(model.scale)
  const pw = decodeFloats(model.pw)
  const pb = decodeFloats(model.pb)
  const w1 = decodeFloats(model.w1)
  const b1 = decodeFloats(model.b1)
  const w2 = decodeFloats(model.w2)
  const b2 = decodeFloats(model.b2)[0]
  const proj = new Float32Array(16 * 16)
  for (let s = 0; s < 16; s++) {
    for (let k = 0; k < 16; k++) proj[s * 16 + k] = pb[k]
    for (let c = 0; c < 96; c++) {
      const x = (features[s * 96 + c] - center[c]) * scale[c]
      for (let k = 0; k < 16; k++) proj[s * 16 + k] += x * pw[c * 16 + k]
    }
    for (let k = 0; k < 16; k++) if (proj[s * 16 + k] < 0) proj[s * 16 + k] = 0
  }
  const hidden = new Float32Array(b1)
  for (let i = 0; i < 256; i++) {
    const x = proj[i]
    if (x === 0) continue
    for (let j = 0; j < 32; j++) hidden[j] += x * w1[i * 32 + j]
  }
  let out = b2
  for (let j = 0; j < 32; j++) out += Math.max(0, hidden[j]) * w2[j]
  return 1 / (1 + Math.exp(-out))
}

function makeClipRaw(frames, channel, patternOffset = 0) {
  const features = new Float32Array(frames * 96)
  for (let step = 0; step < frames; step++) {
    // Distinct temporal envelope so cross-correlation and reversal behave like real speech
    const active = step >= 4 + patternOffset && step <= 13 + patternOffset
    if (active) {
      const pos = step - (4 + patternOffset)
      features[step * 96 + channel] = 2.0 + pos * 0.25
      features[step * 96 + ((channel + 1 + (pos % 3)) % 96)] = 1.5
    } else {
      features[step * 96 + 90] = 0.05 * (step % 2)
    }
  }
  return features
}

function toB64(arr) {
  return Buffer.from(arr.buffer, arr.byteOffset, arr.byteLength).toString('base64')
}

test('exports a version-2 bottleneck classifier, aligns shifted clips, and holds out entire recordings', async () => {
  const negPack = makeSmallNegativePack(
    [makeClipRaw(40, 10), makeClipRaw(40, 20), makeClipRaw(40, 30)],
    [makeClipRaw(40, 40), makeClipRaw(40, 50)]
  )
  const positive = toB64(makeClipRaw(18, 0, 0))
  const shiftedPositive = toB64(makeClipRaw(18, 0, 3))
  const negative = toB64(makeClipRaw(50, 1))
  const speakers = [
    {clips: [positive, positive, shiftedPositive, positive, shiftedPositive]},
    {clips: [positive, shiftedPositive, positive, positive, positive, positive]}
  ]
  const householdSounds = Array(3).fill(negative)
  const {model, hits, miss, similar, generic} = await train(speakers, householdSounds, [], negPack)
  assert.equal(similar, null)
  assert.equal(model.version, 2)
  assert.equal(model.extractor, 'oww-0.5.1-24k-v1')
  assert.equal(hits.length, 2)
  assert.ok(hits.every(x => x > model.threshold / 100), `hits=${hits}, thr=${model.threshold / 100}`)
  assert.ok(miss <= model.threshold / 100, `miss=${miss}, thr=${model.threshold / 100}`)
  assert.ok(generic !== null && generic <= model.threshold / 100, `generic=${generic}, thr=${model.threshold / 100}`)

  const shape = {center: 96, scale: 96, pw: 96 * 16, pb: 16, w1: 256 * 32, b1: 32, w2: 32, b2: 1}
  for (const [field, length] of Object.entries(shape)) {
    const bytes = Buffer.from(model[field], 'base64')
    assert.equal(bytes.length, length * 4)
    for (let i = 0; i < length; i++) assert.ok(Number.isFinite(bytes.readFloatLE(i * 4)))
  }

  // Verify Kotlin inference path matches the trained weights on positive vs negative windows.
  const posScore = kotlinScore(model, makeClipRaw(18, 0, 0).subarray(0, 16 * 96))
  const negScore = kotlinScore(model, makeClipRaw(50, 1).subarray(0, 16 * 96))
  assert.ok(posScore > 0.7 && negScore < 0.2, `posScore=${posScore}, negScore=${negScore}`)

  // Switching only the calibration examples must change the scores, never the weights.
  speakers[1].clips[4] = toB64(makeClipRaw(18, 1))
  householdSounds[2] = positive
  const changed = await train(speakers, householdSounds, [], negPack)
  assert.ok(changed.hits[1] < hits[1] && changed.miss > miss)
  for (const field in shape) assert.equal(changed.model[field], model[field], field)
})

test('uses every model-specific phrase and holds out only the third household sound', async () => {
  const negPack = makeSmallNegativePack(
    [makeClipRaw(40, 50), makeClipRaw(40, 55)],
    [makeClipRaw(40, 60), makeClipRaw(40, 65)]
  )
  const speakers = [{clips: Array(5).fill(toB64(makeClipRaw(18, 0)))}]
  const shared = [10, 15, 20, 25].map(c => toB64(makeClipRaw(50, c)))
  const phrases = [30, 35, 40].map(c => toB64(makeClipRaw(50, c)))
  const {model, similar} = await train(speakers, shared, phrases, negPack)
  assert.ok(Number.isFinite(similar) && similar <= model.threshold / 100)
  // Channel 20 belongs exclusively to householdSounds[2] (held out) so its training mean must stay 0.
  const center = decodeFloats(model.center)
  assert.equal(center[20], 0)
  for (const c of [10, 15, 25, 30, 35, 40]) assert.ok(center[c] > 0, `channel ${c} should be in training mean`)
})

test('bundled negatives.bin asset has valid format and loads cleanly', () => {
  const buf = readFileSync(join(__dirname, '../../main/assets/wake/negatives.bin'))
  assert.equal(buf.subarray(0, 4).toString('ascii'), 'OWWN')
  const dv = new DataView(buf.buffer, buf.byteOffset, buf.byteLength)
  assert.equal(dv.getUint16(4, true), 1)
  assert.equal(dv.getUint16(6, true), 96)
  const trainCount = dv.getUint32(8, true)
  const valCount = dv.getUint32(12, true)
  assert.ok(trainCount >= 100 && valCount >= 30, `train=${trainCount}, val=${valCount}`)
})
