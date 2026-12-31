// Run TF.js in a worker so the UI stays responsive on CPU-only PCs.
'use strict'
// The bundled regenerator runtime assigns this global in strict mode. Declare it
// first so it never tries to construct a function under our no-eval CSP.
var regeneratorRuntime
importScripts('/tf.min.js')

const channels = 96, steps = 16, width = channels * steps

function decode(clip) {
  return new Float32Array(Uint8Array.from(atob(clip), c => c.charCodeAt(0)).buffer)
}

function pack(values) {
  const bytes = new Uint8Array(values.buffer, values.byteOffset, values.byteLength)
  let text = ''
  for (let i = 0; i < bytes.length; i += 8192) text += String.fromCharCode(...bytes.subarray(i, i + 8192))
  return btoa(text)
}

function parseNegativePack(buffer) {
  const bytes = buffer instanceof Uint8Array ? buffer : new Uint8Array(buffer)
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
  if (bytes.byteLength < 16 ||
      bytes[0] !== 79 || bytes[1] !== 87 || bytes[2] !== 87 || bytes[3] !== 78) {
    throw new Error('Invalid negative pack')
  }
  const version = view.getUint16(4, true)
  const ch = view.getUint16(6, true)
  if (version !== 1 || ch !== channels) throw new Error('Incompatible negative pack')
  const trainCount = view.getUint32(8, true)
  const valCount = view.getUint32(12, true)
  let off = 16
  const scale = new Float32Array(channels)
  const offset = new Float32Array(channels)
  for (let c = 0; c < channels; c++) { scale[c] = view.getFloat32(off, true); off += 4 }
  for (let c = 0; c < channels; c++) { offset[c] = view.getFloat32(off, true); off += 4 }
  const total = trainCount + valCount
  const lengths = new Uint16Array(total)
  for (let i = 0; i < total; i++) { lengths[i] = view.getUint16(off, true); off += 2 }
  const trainClips = [], valClips = []
  for (let i = 0; i < total; i++) {
    const clipSteps = lengths[i]
    const clip = new Float32Array(clipSteps * channels)
    for (let s = 0; s < clipSteps; s++) {
      for (let c = 0; c < channels; c++) clip[s * channels + c] = offset[c] + bytes[off++] * scale[c]
    }
    if (i < trainCount) trainClips.push(clip)
    else valClips.push(clip)
  }
  return {trainClips, valClips}
}

function windows(frames, stride = 1) {
  const result = []
  for (let i = 0; i + width <= frames.length; i += channels * stride) {
    result.push(frames.subarray(i, i + width))
  }
  return result
}

function makeRng(seed) {
  let a = seed >>> 0
  return () => {
    a = (a + 0x6D2B79F5) >>> 0
    let t = Math.imul(a ^ (a >>> 15), 1 | a)
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296
  }
}

function randn(rng) {
  return Math.sqrt(-2 * Math.log(Math.max(1e-7, rng()))) * Math.cos(2 * Math.PI * rng())
}

function computeNorm(clips) {
  const mean = new Float32Array(channels)
  const variance = new Float32Array(channels)
  let frames = 0
  for (const clip of clips) {
    const n = clip.length / channels
    for (let s = 0; s < n; s++, frames++) {
      const o = s * channels
      for (let c = 0; c < channels; c++) mean[c] += clip[o + c]
    }
  }
  for (let c = 0; c < channels; c++) mean[c] /= frames
  for (const clip of clips) {
    const n = clip.length / channels
    for (let s = 0; s < n; s++) {
      const o = s * channels
      for (let c = 0; c < channels; c++) {
        const d = clip[o + c] - mean[c]
        variance[c] += d * d
      }
    }
  }
  const scale = new Float32Array(channels)
  for (let c = 0; c < channels; c++) scale[c] = 1 / Math.sqrt(variance[c] / frames + 0.01)
  return {mean, scale}
}

function normWindow(row, mean, scale) {
  const out = new Float32Array(width)
  for (let i = 0; i < width; i++) out[i] = (row[i] - mean[i % channels]) * scale[i % channels]
  return out
}

function bestRelativeShift(normA, normB, stepsA, stepsB, maxShift = 5) {
  let bestShift = 0, bestCos = -2
  for (let sh = -maxShift; sh <= maxShift; sh++) {
    let dot = 0, na = 0, nb = 0, overlap = 0
    for (let s = 0; s < stepsA; s++) {
      const sb = s + sh
      if (sb < 0 || sb >= stepsB) continue
      const oa = s * channels, ob = sb * channels
      for (let c = 0; c < channels; c++) {
        const va = normA[oa + c], vb = normB[ob + c]
        dot += va * vb; na += va * va; nb += vb * vb
      }
      overlap++
    }
    if (overlap < 8) continue
    const cos = dot / Math.max(Math.sqrt(na * nb), 1e-6)
    if (cos > bestCos) { bestCos = cos; bestShift = sh }
  }
  return {shift: bestShift, cos: bestCos}
}

// Align recordings to a common timeline so speech-end jitter across takes does not
// split one phrase across incompatible frame positions.
function alignSpeakers(speakerClips, mean, scale, bgFrame) {
  const flat = []
  for (let si = 0; si < speakerClips.length; si++) {
    for (const clip of speakerClips[si]) {
      const norm = new Float32Array(clip.length)
      for (let i = 0; i < clip.length; i++) norm[i] = (clip[i] - mean[i % channels]) * scale[i % channels]
      flat.push({speaker: si, norm, len: clip.length / channels})
    }
  }
  let medoid = 0, bestSum = -Infinity
  for (let i = 0; i < flat.length; i++) {
    let sum = 0
    for (let j = 0; j < flat.length; j++) {
      if (i !== j) sum += bestRelativeShift(flat[i].norm, flat[j].norm, flat[i].len, flat[j].len).cos
    }
    if (sum > bestSum) { bestSum = sum; medoid = i }
  }
  const aligned = flat.map((item, idx) => ({
    ...item,
    shift: idx === medoid ? 0 : bestRelativeShift(flat[medoid].norm, item.norm, flat[medoid].len, item.len).shift
  }))
  const timelineLen = Math.max(steps + 2, flat[medoid].len)
  const stepEnergy = new Float32Array(timelineLen)
  for (const {norm, len, shift} of aligned) {
    for (let s = 0; s < timelineLen; s++) {
      const src = s + shift
      if (src < 0 || src >= len) continue
      let e = 0
      const o = src * channels
      for (let c = 0; c < channels; c++) { const d = norm[o + c] - bgFrame[c]; e += d * d }
      stepEnergy[s] += Math.sqrt(e)
    }
  }
  const minEnergy = Math.min(...stepEnergy)
  let weighted = 0, total = 0
  for (let s = 0; s < timelineLen; s++) {
    const w = Math.max(0, stepEnergy[s] - minEnergy)
    weighted += s * w; total += w
  }
  const centroid = total > 0 ? weighted / total : timelineLen / 2
  const globalOffset = Math.round(centroid - 9.0)

  const bySpeaker = speakerClips.map(() => [])
  const core = []
  for (const {speaker, norm, len, shift} of aligned) {
    for (const jitter of [-1, 0, 1]) {
      const win = new Float32Array(width)
      for (let s = 0; s < steps; s++) {
        const src = s + shift + globalOffset + jitter
        const dstOff = s * channels
        if (src >= 0 && src < len) win.set(norm.subarray(src * channels, (src + 1) * channels), dstOff)
        else win.set(bgFrame, dstOff)
      }
      bySpeaker[speaker].push(win)
      if (jitter === 0) core.push(win)
    }
  }
  return {bySpeaker, core}
}

function timeStretch(win, rate, bgFrame) {
  const out = new Float32Array(width)
  const center = (steps - 1) / 2
  for (let s = 0; s < steps; s++) {
    const src = center + (s - center) * rate
    const dstOff = s * channels
    if (src < 0 || src > steps - 1) {
      out.set(bgFrame, dstOff)
    } else {
      const lo = Math.floor(src), hi = Math.min(steps - 1, lo + 1)
      const alpha = src - lo
      const oLo = lo * channels, oHi = hi * channels
      for (let c = 0; c < channels; c++) {
        out[dstOff + c] = win[oLo + c] * (1 - alpha) + win[oHi + c] * alpha
      }
    }
  }
  return out
}

// Reversed, block-shuffled, and half-spliced utterances force the classifier to learn
// the temporal phoneme sequence rather than just the speaker's voice timbre.
function buildSyntheticNegatives(corePos, negPool, rng) {
  const hard = []
  const orders = [[2, 3, 0, 1], [1, 0, 3, 2], [3, 1, 2, 0], [0, 2, 1, 3]]
  for (const p of corePos) {
    const rev = new Float32Array(width)
    for (let s = 0; s < steps; s++) {
      rev.set(p.subarray((steps - 1 - s) * channels, (steps - s) * channels), s * channels)
    }
    hard.push(rev)
    for (const ord of orders) {
      const shuf = new Float32Array(width)
      for (let b = 0; b < 4; b++) {
        shuf.set(p.subarray(ord[b] * 4 * channels, (ord[b] + 1) * 4 * channels), b * 4 * channels)
      }
      hard.push(shuf)
    }
    for (let k = 0; k < 6; k++) {
      const neg = negPool[Math.floor(rng() * negPool.length)]
      const cut = 5 + Math.floor(rng() * 4)
      const pref = new Float32Array(width)
      pref.set(p.subarray(0, cut * channels), 0)
      pref.set(neg.subarray(cut * channels), cut * channels)
      hard.push(pref)
      const suff = new Float32Array(width)
      suff.set(neg.subarray(0, (steps - cut) * channels), 0)
      suff.set(p.subarray((steps - cut) * channels), (steps - cut) * channels)
      hard.push(suff)
    }
  }
  return hard
}

function augmentPositives(bySpeaker, hhNorms, genNorms, bgFrame, totalCount, rng) {
  const out = []
  const perSpeaker = Math.max(120, Math.ceil(totalCount / bySpeaker.length))
  const bgPool = hhNorms.length > 0 ? hhNorms : genNorms
  for (const wins of bySpeaker) {
    const target = out.length + perSpeaker
    for (const w of wins) out.push(w)
    while (out.length < target) {
      let a = wins[Math.floor(rng() * wins.length)]
      if (rng() < 0.6) a = timeStretch(a, 0.85 + rng() * 0.30, bgFrame)
      const b = wins[Math.floor(rng() * wins.length)]
      const bg = rng() < 0.5
        ? bgPool[Math.floor(rng() * bgPool.length)]
        : genNorms[Math.floor(rng() * genNorms.length)]
      const mixPos = rng() < 0.5 ? 0 : rng() * 0.35
      const mixBg = rng() * 0.20
      const gain = 0.88 + rng() * 0.24
      const noiseStd = 0.06 + rng() * 0.12
      const row = new Float32Array(width)
      for (let i = 0; i < width; i++) {
        let v = a[i] * (1 - mixPos) + b[i] * mixPos
        v = v * (1 - mixBg) + bg[i] * mixBg
        row[i] = v * gain + randn(rng) * noiseStd
      }
      out.push(row)
    }
  }
  return out
}

// Pad a trimmed positive recording with training household background frames so evaluation
// matches continuous standby scanning even when speech-end alignment shifted within the clip.
function padPositiveClip(clip, padClip, padSteps = 5) {
  const clipSteps = clip.length / channels
  const padLen = padClip.length / channels
  const out = new Float32Array((clipSteps + padSteps * 2) * channels)
  for (let s = 0; s < padSteps; s++) {
    const a = (s % padLen) * channels
    const b = ((s + 10) % padLen) * channels
    out.set(padClip.subarray(a, a + channels), s * channels)
    out.set(padClip.subarray(b, b + channels), (padSteps + clipSteps + s) * channels)
  }
  out.set(clip, padSteps * channels)
  return out
}

function pairScore(scores) {
  let best = 0
  for (let i = 1; i < scores.length; i++) best = Math.max(best, Math.min(scores[i - 1], scores[i]))
  return best
}

async function loadNegatives(provided) {
  if (provided) return parseNegativePack(provided)
  const res = await fetch('/negatives.bin', {credentials: 'omit'})
  if (!res.ok) throw new Error('Failed to load negative features')
  return parseNegativePack(await res.arrayBuffer())
}

async function train({speakers, householdSounds, similarPhrases, extractor, negatives}) {
  await tf.setBackend('cpu')
  await tf.ready()
  self.postMessage({progress: 2})
  const negPack = await loadNegatives(negatives)
  const rng = makeRng(42)

  // Split entire utterances, never overlapping windows from the same recording.
  // Keep holdouts fixed so a newly added example always participates in retraining.
  const trainSpeakerClips = speakers.map(s => s.clips.filter((_, i) => i !== 4).map(decode))
  const valSpeakerClips = speakers.map(s => decode(s.clips[4]))
  const trainHousehold = householdSounds.filter((_, i) => i !== 2).map(decode)
  const valHousehold = decode(householdSounds[2])
  const similarClips = similarPhrases.map(decode)

  const normClips = [...negPack.trainClips, ...trainHousehold, ...similarClips, ...trainSpeakerClips.flat()]
  const {mean, scale} = computeNorm(normClips)

  const bgFrame = new Float32Array(channels)
  let bgFrames = 0
  for (const h of trainHousehold) {
    const n = h.length / channels
    for (let s = 0; s < n; s++, bgFrames++) {
      for (let c = 0; c < channels; c++) bgFrame[c] += (h[s * channels + c] - mean[c]) * scale[c]
    }
  }
  if (bgFrames > 0) for (let c = 0; c < channels; c++) bgFrame[c] /= bgFrames

  const {bySpeaker, core} = alignSpeakers(trainSpeakerClips, mean, scale, bgFrame)
  const hhNorms = trainHousehold.flatMap(c => windows(c, 1).map(w => normWindow(w, mean, scale)))
  const simNorms = similarClips.flatMap(c => windows(c, 1).map(w => normWindow(w, mean, scale)))
  const genNorms = negPack.trainClips.flatMap(c => windows(c, 2).map(w => normWindow(w, mean, scale)))
  const synthHard = buildSyntheticNegatives(core, genNorms.length ? genNorms : hhNorms, rng)
  const allNegPool = [...genNorms, ...hhNorms, ...simNorms, ...synthHard]
  self.postMessage({progress: 5})

  const model = tf.sequential()
  model.add(tf.layers.reshape({inputShape: [width], targetShape: [steps, channels]}))
  model.add(tf.layers.dense({
    units: 16, activation: 'relu',
    kernelRegularizer: tf.regularizers.l2({l2: 0.003}),
    kernelInitializer: tf.initializers.glorotUniform({seed: 42})
  }))
  model.add(tf.layers.dropout({rate: 0.15, seed: 43}))
  model.add(tf.layers.flatten())
  model.add(tf.layers.dense({
    units: 32, activation: 'relu',
    kernelRegularizer: tf.regularizers.l2({l2: 0.004}),
    kernelInitializer: tf.initializers.glorotUniform({seed: 44})
  }))
  model.add(tf.layers.dropout({rate: 0.25, seed: 45}))
  model.add(tf.layers.dense({
    units: 1, activation: 'sigmoid',
    kernelRegularizer: tf.regularizers.l2({l2: 0.002}),
    kernelInitializer: tf.initializers.glorotUniform({seed: 46})
  }))

  function predictRows(rows) {
    const out = new Float32Array(rows.length)
    const chunk = 1024
    for (let i = 0; i < rows.length; i += chunk) {
      const len = Math.min(chunk, rows.length - i)
      const flat = new Float32Array(len * width)
      for (let k = 0; k < len; k++) flat.set(rows[i + k], k * width)
      const preds = tf.tidy(() => model.predict(tf.tensor2d(flat, [len, width])).dataSync())
      out.set(preds, i)
    }
    return out
  }

  async function fitStage(posList, negList, lr, epochs, startPct, endPct) {
    const n = posList.length + negList.length
    const xFlat = new Float32Array(n * width)
    const yFlat = new Float32Array(n)
    const order = Array.from({length: n}, (_, i) => i)
    for (let i = n - 1; i > 0; i--) {
      const j = Math.floor(rng() * (i + 1))
      const tmp = order[i]; order[i] = order[j]; order[j] = tmp
    }
    for (let i = 0; i < n; i++) {
      const idx = order[i]
      if (idx < posList.length) { xFlat.set(posList[idx], i * width); yFlat[i] = 1 }
      else { xFlat.set(negList[idx - posList.length], i * width); yFlat[i] = 0 }
    }
    model.compile({optimizer: tf.train.adam(lr), loss: 'binaryCrossentropy'})
    const tx = tf.tensor2d(xFlat, [n, width])
    const ty = tf.tensor2d(yFlat, [n, 1])
    try {
      await model.fit(tx, ty, {
        epochs, batchSize: 64, shuffle: false,
        callbacks: {
          onEpochEnd: epoch => self.postMessage({
            progress: Math.round(startPct + (endPct - startPct) * (epoch + 1) / epochs)
          })
        }
      })
    } finally {
      tx.dispose()
      ty.dispose()
    }
  }

  // Stage 1: broad negative coverage across general speech, household sounds, and synthetic hard negatives.
  const s1Neg = []
  const genSampleCount = Math.min(800, genNorms.length)
  for (let i = 0; i < genSampleCount; i++) s1Neg.push(genNorms[Math.floor(rng() * genNorms.length)])
  for (const h of hhNorms) s1Neg.push(h)
  for (const s of simNorms) { s1Neg.push(s); s1Neg.push(s) }
  for (const h of synthHard) s1Neg.push(h)
  const posTarget = Math.max(480, speakers.length * 240)
  await fitStage(
    augmentPositives(bySpeaker, hhNorms, genNorms.length ? genNorms : hhNorms, bgFrame, posTarget, rng),
    s1Neg, 0.002, 18, 5, 40
  )

  // Stage 2 & 3: mine highest-scoring negatives from the entire pool and refine the boundary.
  const stages = [
    {lr: 0.0009, epochs: 15, start: 44, end: 70},
    {lr: 0.0004, epochs: 12, start: 74, end: 95}
  ]
  for (const st of stages) {
    const scores = predictRows(allNegPool)
    const ranked = Array.from({length: allNegPool.length}, (_, i) => i)
    ranked.sort((a, b) => scores[b] - scores[a])
    const hardCount = Math.min(500, ranked.length)
    const randCount = Math.min(500, allNegPool.length)
    const negBatch = []
    for (let i = 0; i < hardCount; i++) negBatch.push(allNegPool[ranked[i]])
    for (let i = 0; i < randCount; i++) negBatch.push(allNegPool[Math.floor(rng() * allNegPool.length)])
    for (const h of hhNorms) negBatch.push(h)
    for (const s of simNorms) { negBatch.push(s); negBatch.push(s) }
    self.postMessage({progress: st.start})
    const posBatch = augmentPositives(bySpeaker, hhNorms, genNorms.length ? genNorms : hhNorms, bgFrame, posTarget + 40, rng)
    await fitStage(posBatch, negBatch, st.lr, st.epochs, st.start, st.end)
  }

  function scoreClips(clips) {
    const allWins = [], offsets = []
    for (const clip of clips) {
      const ws = windows(clip, 1)
      offsets.push([allWins.length, ws.length])
      for (const w of ws) allWins.push(normWindow(w, mean, scale))
    }
    const preds = allWins.length ? predictRows(allWins) : new Float32Array(0)
    return offsets.map(([start, len]) => pairScore(preds.subarray(start, start + len)))
  }

  const hits = scoreClips(valSpeakerClips.map(c => padPositiveClip(c, trainHousehold[0], 5)))
  const miss = scoreClips([valHousehold])[0]
  const similar = similarClips.length ? Math.max(...scoreClips(similarClips)) : null
  const genericScores = negPack.valClips.length ? scoreClips(negPack.valClips) : []
  const genericSorted = [...genericScores].sort((a, b) => a - b)
  const generic = genericSorted.length ? genericSorted[genericSorted.length - 1] : null
  const genericP95 = genericSorted.length >= 2 ? genericSorted[genericSorted.length - 2] : (generic ?? 0)

  if (![...hits, miss].every(Number.isFinite) ||
      (similar !== null && !Number.isFinite(similar)) ||
      (generic !== null && !Number.isFinite(generic))) {
    throw new Error('Invalid evaluation')
  }

  const sortedHits = [...hits].sort((a, b) => a - b)
  const q = (sortedHits.length - 1) / 4
  const low = sortedHits[Math.floor(q)], high = sortedHits[Math.ceil(q)]
  const quartile = low + (high - low) * (q % 1)
  const familyCutoff = Math.min(Math.round(quartile * 100) - 8, Math.floor(sortedHits[0] * 100) - 2)
  const negFloor = Math.max(Math.ceil(miss * 100) + 4, Math.ceil(genericP95 * 100) + 8)
  const target = familyCutoff >= negFloor ? Math.min(familyCutoff, 85) : negFloor
  const threshold = Math.min(95, Math.max(50, negFloor, target))

  const [pw, pb, w1, b1, w2, b2] = model.getWeights().map(t => pack(t.dataSync()))
  model.dispose()
  self.postMessage({progress: 100})
  self.postMessage({
    model: {
      version: 2, extractor, threshold,
      center: pack(mean), scale: pack(scale),
      pw, pb, w1, b1, w2, b2
    },
    hits, miss, similar, generic
  })
}

self.onmessage = event => train(event.data).catch(() => {
  self.postMessage({error: true})
})
