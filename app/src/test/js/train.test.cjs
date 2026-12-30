// Run after prepareWakeAssets. Uses the exact TensorFlow.js distribution bundled in the APK.
const assert = require('node:assert/strict')
const {readFileSync} = require('node:fs')
const {join} = require('node:path')
const {test} = require('node:test')
const vm = require('node:vm')
const tf = require('../../../build/generated/wakeAssets/wake/tf.min.js')

async function train(speakers, householdSounds, similarPhrases) {
  const messages = []
  const self = {postMessage: data => messages.push(data)}
  const context = vm.createContext({
    self, atob, btoa, Float32Array, Uint8Array,
    importScripts(path) {
      assert.equal(path, '/tf.min.js')
      context.tf = tf
    }
  })
  vm.runInContext(readFileSync(join(__dirname, '../../main/assets/wake/train.js'), 'utf8'), context)
  await self.onmessage({data: {speakers, householdSounds, similarPhrases, extractor: 'oww-0.5.1-24k-v1'}})
  const result = messages.pop()
  assert.ok(result.model)
  assert.equal(messages.at(-1).progress, 100)
  return result
}

function clip(frames, channel) {
  const features = new Float32Array(frames * 96)
  for (let step = 0; step < frames; step++) {
    features[step * 96 + channel] = 1
    features[step * 96 + 2] = 0.1 * (step % 2)
  }
  return Buffer.from(features.buffer).toString('base64')
}

test('exports a fixed-size classifier and holds out entire recordings', async () => {
  const positive = clip(18, 0)
  const negative = clip(50, 1)
  const speakers = [{clips: Array(5).fill(positive)}, {clips: Array(6).fill(positive)}]
  const householdSounds = Array(3).fill(negative)
  const {model, hits, miss, similar} = await train(speakers, householdSounds, [])
  assert.equal(similar, null)
  assert.equal(model.version, 1)
  assert.equal(model.extractor, 'oww-0.5.1-24k-v1')
  assert.equal(hits.length, 2)
  assert.ok(hits.every(x => x > model.threshold / 100))
  assert.ok(miss <= model.threshold / 100)
  const shape = {center: 96, scale: 96, reference: 384, w1: 1536 * 32, b1: 32, w2: 32, b2: 1}
  for (const [field, length] of Object.entries(shape)) {
    const bytes = Buffer.from(model[field], 'base64')
    assert.equal(bytes.length, length * 4)
    for (let i = 0; i < length; i++) assert.ok(Number.isFinite(bytes.readFloatLE(i * 4)))
  }

  // Switching only the calibration examples must change the scores, never the weights.
  speakers[1].clips[4] = clip(18, 1)
  householdSounds[2] = clip(50, 0)
  const changed = await train(speakers, householdSounds, [])
  assert.ok(changed.hits[1] < hits[1] && changed.miss > miss)
  for (const field in shape) assert.ok(changed.model[field] === model[field], field)
})

test('uses every model-specific phrase and holds out only the third household sound', async () => {
  const speakers = [{clips: Array(5).fill(clip(18, 0))}]
  const shared = [1, 3, 4, 5].map(c => clip(50, c))
  const phrases = [6, 7, 8].map(c => clip(50, c))
  const {model, similar} = await train(speakers, shared, phrases)
  assert.ok(Number.isFinite(similar) && similar <= model.threshold / 100)
  // Each recording has its own channel. The mean covers exactly the training recordings.
  const center = Buffer.from(model.center, 'base64')
  assert.equal(center.readFloatLE(4 * 4), 0)
  for (const c of [1, 3, 5, 6, 7, 8]) assert.ok(center.readFloatLE(c * 4) > 0)
})

test('reports a similar phrase that still triggers even when the held-out sound does not', async () => {
  const speakers = [{clips: Array(5).fill(clip(18, 0))}]
  const shared = Array(3).fill(clip(50, 1))
  const phrases = [clip(50, 2), clip(50, 0), clip(50, 3)]
  const {similar, hits, miss, model} = await train(speakers, shared, phrases)
  assert.equal(similar, hits[0])
  assert.ok(similar > model.threshold / 100)
  assert.ok(miss <= model.threshold / 100)
})
