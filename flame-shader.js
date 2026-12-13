// One field for Shaders.com and local WebGL. Coordinates are in mascot widths,
// with the origin in the bowl, positive Y up. No texture or previous frame.
const flareCount = 12;
const flameShader = `
fn hashCell(p: vec2f) -> f32 {
  let a: vec3f = fract(vec3f(p.x, p.y, p.x) * vec3f(0.1031, 0.1030, 0.0973));
  let b: vec3f = a + vec3f(dot(a, a.yzx + vec3f(33.33)));
  return fract((b.x + b.y) * b.z);
}

fn valueNoise(p: vec2f) -> f32 {
  let cell: vec2f = floor(p);
  let f: vec2f = fract(p);
  let w: vec2f = f * f * (vec2f(3.0) - 2.0 * f);
  let lo: f32 = mix(hashCell(cell), hashCell(cell + vec2f(1.0, 0.0)), w.x);
  let hi: f32 = mix(hashCell(cell + vec2f(0.0, 1.0)), hashCell(cell + vec2f(1.0)), w.x);
  return 2.0 * mix(lo, hi, w.y) - 1.0;
}

fn octave(p: vec2f) -> vec2f {
  return vec2f(1.71 * p.x - 1.08 * p.y, 1.08 * p.x + 1.71 * p.y) + vec2f(9.7, 4.3);
}

fn fbm(p: vec2f) -> f32 {
  let a: vec2f = octave(p);
  let b: vec2f = octave(a);
  return 0.54 * valueNoise(p) + 0.27 * valueNoise(a) + 0.13 * valueNoise(b) + 0.06 * valueNoise(octave(b));
}

fn joinLobes(a: f32, b: f32, radius: f32) -> f32 {
  let overlap: f32 = max(0.0, radius - abs(a - b));
  return min(a, b) - 0.25 * overlap * overlap / radius;
}

// Two asymmetric tapering tongues blend into a circular, stationary base.
fn flameDistance(p: vec2f) -> f32 {
  let y: f32 = max(p.y, 0.0);
  let spine: f32 = -0.095 + 0.145 * smoothstep(0.06, 0.502, y) - 0.038 * smoothstep(0.422, 0.54, y);
  let crest: f32 = abs(p.x - spine) - 0.203 + y * (0.275 + 0.245 * y);
  let hook: f32 = 0.146 + 0.047 * smoothstep(0.09, 0.31, y) - 0.019 * smoothstep(0.27, 0.36, y);
  let side: f32 = abs(p.x - hook) - 0.15 + y * (0.195 + 0.748 * y);
  let crown: f32 = joinLobes(crest, side, 0.051);
  return mix(length(p) - 0.298, crown, smoothstep(-0.015, 0.085, p.y));
}

fn fireColor(heat: f32, ink: vec3f) -> vec3f {
  let saturated: vec3f = max(vec3f(0.0), (ink - vec3f(0.34)) / 0.66);
  let mid: vec3f = mix(saturated, ink, 0.095);
  let body: vec3f = mix(mid * 0.14, mid, smoothstep(0.05, 0.47, heat));
  let light: vec3f = mix(body, ink, smoothstep(0.38, 0.68, heat));
  let edge: vec3f = mix(light, mix(ink, vec3f(1.0, 0.88, 0.62), 0.68), smoothstep(0.62, 0.87, heat));
  return mix(edge, vec3f(1.0, 0.985, 0.96), smoothstep(0.85, 1.08, heat));
}

fn burn(p: vec2f, t: f32, power: f32, ink: vec3f, halo: f32, flare: f32) -> vec4f {
  // Sample progressively shorter travel times per unit of height. The same
  // eddies stretch and accelerate as they rise from the bowl into the tips.
  let height: f32 = max(0.0, p.y + 0.30);
  let flow: f32 = height / (1.0 + 0.64 * height) - 0.315 * t;
  let lift: f32 = smoothstep(-0.055, 0.46, p.y);
  let draft: f32 = valueNoise(vec2f(5.6 * flow + 9.1, 0.29 * t + 3.4));
  let stream: vec2f = vec2f(p.x * 5.5 + 0.52 * draft, flow * 4.8);
  let billow: f32 = fbm(stream + vec2f(0.17 * t, 7.31));
  let curl: f32 = fbm(stream * 1.75 + vec2f(1.46 * billow + 3.5, 0.46 * billow - 0.38 * t));
  let eddy: vec2f = vec2f(stream.x * 4.6 + 2.7 * curl, flow * 14.2 + billow - 0.84 * t);
  let ripples: f32 = 0.67 * valueNoise(eddy) + 0.33 * valueNoise(octave(eddy));
  let wind: f32 = 0.078 * draft + 0.105 * billow + 0.043 * curl + 0.012 * ripples;
  let rise: f32 = 0.095 * curl + 0.088 * billow + 0.018 * ripples;
  let turbulence: f32 = (power * (0.028 + lift) + 0.32 * flare) * smoothstep(-0.298, -0.18, p.y);
  let q: vec2f = p + turbulence * vec2f(wind, rise);
  let d: f32 = flameDistance(q);
  let rim: f32 = abs(d);
  let aura: f32 = halo * (0.16 * exp(-rim * 27.0) + 0.18 * exp(-rim * 76.0));

  // A second, more volatile contour sheds wisps into the air above the rim.
  let fringe: f32 = d - (0.021 + 0.061 * lift) * power * (0.53 + curl + 1.13 * ripples);
  let wisp: f32 = smoothstep(-0.20, 0.51, curl + 0.65 * billow + 0.32 * ripples) * exp(-abs(fringe) * 205.0);
  let vapor: vec3f = ink * (aura + wisp * lift * (power + flare));
  if (d > 0.014) { return vec4f(vapor, 0.0); }

  // Sweep folded sheets through the bowl. Their hot seams travel upward
  // while the outer silhouette stays anchored at the bottom.
  let bowl: f32 = 1.0 - smoothstep(-0.29, -0.025, p.y);
  let bend: f32 = 0.064 * sin(11.7 * p.y - 2.64 + 0.93 * draft);
  let meander: f32 = power * (0.053 * draft + 0.073 * billow + 0.022 * curl + 0.005 * ripples);
  let strand: f32 = q.x - bend + meander;
  let phase: f32 = strand * 20.6 + 0.51 * sin(14.0 * flow + 2.3 * billow);
  let fold: f32 = sin(phase);
  let seam: f32 = abs(fold + 0.14 * curl);
  let sheet: f32 = 0.25 * exp(-seam * 3.4) + 0.18 * exp(-seam * 35.0);
  let fine: f32 = sin(phase * 5.0 + 1.4 * curl + 0.68 * ripples);
  let border: f32 = abs(d + 0.035 + (0.025 * curl + 0.006 * ripples) * power);
  let streak: f32 = 0.24 * exp(-border * 47.0) + 0.17 * exp(-border * 285.0);
  let flame: f32 = 0.41 + 0.105 * fold + 0.07 * lift + 0.16 * billow + 0.079 * curl + 0.032 * fine;
  let root: f32 = abs(d + 0.018 + 0.035 * (1.0 + sin(14.0 * strand + p.y * 5.0)));
  let band: f32 = sheet * (1.0 - bowl * 0.63) + bowl * (0.09 + 0.36 * exp(-root * 172.0));
  let light: f32 = flame + band + streak + 0.33 * exp(-rim * 170.0) + flare * (0.40 + 0.18 * curl);
  let density: f32 = 1.0 - smoothstep(-0.005, 0.008, d);
  let body: vec3f = fireColor(light, ink) * (0.61 + 0.52 * power);
  return vec4f(mix(vapor, body, density), density);
}

// Move the cell grid itself upward; each ember has a stable size and phase.
fn sparks(p: vec2f, t: f32, scale: f32) -> f32 {
  let sway: f32 = 0.028 * sin(10.0 * p.y + 13.0 * p.x - t * 1.15);
  let v: vec2f = vec2f(p.x + sway, p.y - t * 0.17) * scale;
  let cell: vec2f = floor(v);
  let seed: f32 = hashCell(cell);
  let jitter: vec2f = vec2f(seed, hashCell(cell + vec2f(7.32, 2.84)));
  let delta: vec2f = (fract(v) - vec2f(0.12) - jitter * 0.76) * vec2f(1.0, 0.54);
  let dist: f32 = length(delta) / (0.013 + 0.014 * seed);
  let fire: f32 = exp(-dist * dist) + 0.19 * exp(-0.65 * dist);
  return fire * smoothstep(-0.64, 1.0, sin((2.3 + 2.9 * seed) * t + seed * 52.0));
}

// Expand a small cloud of seeded cells from the contact point. Each spark
// stretches along its flight path without a particle buffer or a loop.
fn scatterSparks(delta: vec2f, age: f32, source: vec2f) -> f32 {
  let spread: f32 = 0.035 + 0.47 * age * (2.0 - age);
  let cloud: vec2f = (delta - vec2f(0.0, age * (0.69 - 0.18 * age))) * (3.3 / spread);
  if (max(abs(cloud.x), abs(cloud.y)) > 4.0) { return 0.0; }
  let cell: vec2f = floor(cloud);
  let seed: f32 = hashCell(cell + source * 37.0);
  let star: vec2f = cell + vec2f(0.18) + 0.64 * vec2f(seed, hashCell(cell + vec2f(4.1, 6.7)));
  let axis: vec2f = normalize(star + vec2f(0.0, 2.2));
  let offset: vec2f = cloud - star;
  let streak: vec2f = offset - 0.61 * dot(offset, axis) * axis;
  let dist: f32 = length(streak) / (0.025 + 0.025 * seed);
  let life: f32 = (1.0 - smoothstep(2.0, 3.5, length(star))) * (1.0 - smoothstep(0.38 + 0.33 * seed, 1.0, age));
  return life * (1.6 * exp(-dist * dist) + 0.36 * exp(-0.68 * dist));
}

fn flamePoint(st: vec2f) -> vec2f {
  return vec2f((st.x - 0.5) * 1.44, (0.5 - st.y) * 1.12 + 0.08);
}

fn livingFlame(st: vec2f, t: f32, power: f32, ink: vec3f, halo: f32, flecks: f32,
               tick: f32, taps: array<vec3f, ${flareCount}>) -> vec4f {
  let p: vec2f = flamePoint(st);
  let side: f32 = abs(p.x);
  // Use the full side and top margins for embers without rescaling the flame or taps.
  let reach: f32 = length(p / vec2f(0.72, 0.64));
  let airFade: f32 = 1.0 - smoothstep(0.66, 1.0, reach);
  let radius: f32 = length(p);
  let aboveScreen: f32 = p.y + 0.38;
  var rgb: vec3f = vec3f(0.0);
  if (halo > 0.0) {
    let air: f32 = 0.30 * exp(-radius * radius * 5.8) * smoothstep(-0.48, -0.25, p.y) * smoothstep(0.20, 0.35, radius);
    let glass: f32 = length(vec2f(p.x, aboveScreen * 3.8));
    let contact: f32 = 0.82 * exp(-glass * 24.0);
    rgb = ink * (air + contact) * (0.45 + 0.75 * power);
  }
  if (flecks > 0.0 && power > 0.0) {
    let scatter: f32 = sparks(p, t, 11.0) + 0.83 * sparks(p + vec2f(3.1), t * 1.63, 16.0);
    let emission: f32 = smoothstep(-0.34, -0.11, p.y) * smoothstep(0.25, 0.33, radius);
    rgb += (ink + vec3f(0.28, 0.21, 0.11)) * scatter * emission * power;
  }
  // Taps are newest first. Each wake keeps rising on its own clock, even
  // when a new tap lands in the same place. Saturate the combined push.
  var push: vec2f = vec2f(0.0);
  var cinders: f32 = 0.0;
  for (var i: i32 = 0; i < ${flareCount}; i++) {
    let tap: vec3f = taps[i];
    let age: f32 = tick - tap.z;
    if (age >= 1.0) { break; }
    let source: vec2f = flamePoint(tap.xy);
    let delta: vec2f = p - source;
    let wake: vec2f = vec2f(delta.x, (delta.y - age * 0.76) * 0.71);
    let width: f32 = 0.114 + 0.19 * age;
    let pulse: f32 = smoothstep(0.0, 0.064, age) * (1.0 - smoothstep(0.16, 0.93, age));
    let heat: f32 = pulse * exp(-dot(wake, wake) / (width * width));
    push += heat * vec2f(0.49 * delta.x + 0.17 * source.x, 1.0);
    if (flecks > 0.0) {
      cinders += scatterSparks(delta, age, source + vec2f(tap.z));
    }
  }
  push /= sqrt(1.0 + 1.56 * push.y * push.y);
  rgb += ink * (0.14 * halo * push.y) + mix(ink, vec3f(1.0, 0.91, 0.72), 0.72) * cinders;
  var flame: vec4f = vec4f(0.0);
  if (side < 0.48 && p.y > -0.46 && p.y < 0.60) {
    let thrust: f32 = 0.115 * smoothstep(-0.13, 0.19, p.y) * (1.0 - smoothstep(0.39, 0.60, p.y));
    let base: f32 = smoothstep(0.10, 0.30, -p.y);
    var plume: vec2f = p - push * vec2f(1.0 - base, thrust);
    if (base > 0.0) {
      // Let the current climb from a fixed tip. Sampling across the width
      // bends each edge differently without rocking the whole mascot.
      let current: f32 = valueNoise(vec2f(5.5 * p.x + 2.3, 11.0 * aboveScreen - 0.75 * t));
      let wave: f32 = sin(23.0 * aboveScreen - 1.4 * t + 0.4);
      let bend: f32 = 0.007 + power * (0.017 * wave + 0.021 * current);
      plume.x -= base * smoothstep(0.0, 0.07, aboveScreen) * bend;
      plume.y += (0.38 - 0.298) * base * exp(-20.0 * abs(plume.x));
    }
    let margin: f32 = max(side, -p.y);
    flame = burn(plume, t, power, ink, halo, push.y) * (1.0 - smoothstep(0.38, 0.46, margin));
  }

  // Preserve the original tip and phone-contact falloff on the plume. Only
  // exposed sky uses the wider, elliptical fade instead of the old canvas mask.
  let tip: f32 = 1.0 - smoothstep(0.53, 0.60, p.y);
  let light: vec3f = rgb * mix(airFade, tip, flame.a) + flame.rgb * tip;
  let color: vec3f = clamp(light, vec3f(0.0), vec3f(1.0));
  let top: f32 = mix(1.0, min(1.0, st.y / 0.10), flame.a);
  let bottom: f32 = min(1.0, (1.0 - st.y) / 0.11);

  // Premultiplied emission: keep the body solid, but never lay black over the sky.
  let alpha: f32 = max(flame.a * tip, max(color.r, max(color.g, color.b)));
  return vec4f(color, alpha) * (top * bottom);
}
`;
