#version 100
// Living Flame from design/landing/flame-shader.js, translated by flame.js's glslField.
// Premultiplied sRGB for a transparent Android texture, just like the WebGL surface.
precision highp float;
varying highp vec2 uv;
uniform vec3 tint;
uniform float seconds;
uniform vec3 touches[12];

float hashCell(vec2 p) {
  vec3 a = fract(vec3(p.x, p.y, p.x) * vec3(0.1031, 0.1030, 0.0973));
  vec3 b = a + vec3(dot(a, a.yzx + vec3(33.33)));
  return fract((b.x + b.y) * b.z);
}

float valueNoise(vec2 p) {
  vec2 cell = floor(p);
  vec2 f = fract(p);
  vec2 w = f * f * (vec2(3.0) - 2.0 * f);
  float lo = mix(hashCell(cell), hashCell(cell + vec2(1.0, 0.0)), w.x);
  float hi = mix(hashCell(cell + vec2(0.0, 1.0)), hashCell(cell + vec2(1.0)), w.x);
  return 2.0 * mix(lo, hi, w.y) - 1.0;
}

vec2 octave(vec2 p) {
  return vec2(1.71 * p.x - 1.08 * p.y, 1.08 * p.x + 1.71 * p.y) + vec2(9.7, 4.3);
}

float fbm(vec2 p) {
  vec2 a = octave(p);
  vec2 b = octave(a);
  return 0.54 * valueNoise(p) + 0.27 * valueNoise(a) + 0.13 * valueNoise(b) + 0.06 * valueNoise(octave(b));
}

float joinLobes(float a, float b, float radius) {
  float overlap = max(0.0, radius - abs(a - b));
  return min(a, b) - 0.25 * overlap * overlap / radius;
}

// Two asymmetric tapering tongues blend into a circular, stationary base.
float flameDistance(vec2 p) {
  float y = max(p.y, 0.0);
  float spine = -0.095 + 0.145 * smoothstep(0.06, 0.502, y) - 0.038 * smoothstep(0.422, 0.54, y);
  float crest = abs(p.x - spine) - 0.203 + y * (0.275 + 0.245 * y);
  float hook = 0.146 + 0.047 * smoothstep(0.09, 0.31, y) - 0.019 * smoothstep(0.27, 0.36, y);
  float side = abs(p.x - hook) - 0.15 + y * (0.195 + 0.748 * y);
  float crown = joinLobes(crest, side, 0.051);
  return mix(length(p) - 0.298, crown, smoothstep(-0.015, 0.085, p.y));
}

vec3 fireColor(float heat, vec3 ink) {
  vec3 saturated = max(vec3(0.0), (ink - vec3(0.34)) / 0.66);
  vec3 mid = mix(saturated, ink, 0.095);
  vec3 body = mix(mid * 0.14, mid, smoothstep(0.05, 0.47, heat));
  vec3 light = mix(body, ink, smoothstep(0.38, 0.68, heat));
  vec3 edge = mix(light, mix(ink, vec3(1.0, 0.88, 0.62), 0.68), smoothstep(0.62, 0.87, heat));
  return mix(edge, vec3(1.0, 0.985, 0.96), smoothstep(0.85, 1.08, heat));
}

vec4 burn(vec2 p, float t, float power, vec3 ink, float halo, float flare) {
  // Sample progressively shorter travel times per unit of height. The same
  // eddies stretch and accelerate as they rise from the bowl into the tips.
  float height = max(0.0, p.y + 0.30);
  float flow = height / (1.0 + 0.64 * height) - 0.315 * t;
  float lift = smoothstep(-0.055, 0.46, p.y);
  float draft = valueNoise(vec2(5.6 * flow + 9.1, 0.29 * t + 3.4));
  vec2 stream = vec2(p.x * 5.5 + 0.52 * draft, flow * 4.8);
  float billow = fbm(stream + vec2(0.17 * t, 7.31));
  float curl = fbm(stream * 1.75 + vec2(1.46 * billow + 3.5, 0.46 * billow - 0.38 * t));
  vec2 eddy = vec2(stream.x * 4.6 + 2.7 * curl, flow * 14.2 + billow - 0.84 * t);
  float ripples = 0.67 * valueNoise(eddy) + 0.33 * valueNoise(octave(eddy));
  float wind = 0.078 * draft + 0.105 * billow + 0.043 * curl + 0.012 * ripples;
  float rise = 0.095 * curl + 0.088 * billow + 0.018 * ripples;
  float turbulence = (power * (0.028 + lift) + 0.32 * flare) * smoothstep(-0.298, -0.18, p.y);
  vec2 q = p + turbulence * vec2(wind, rise);
  float d = flameDistance(q);
  float rim = abs(d);
  float aura = halo * (0.16 * exp(-rim * 27.0) + 0.18 * exp(-rim * 76.0));

  // A second, more volatile contour sheds wisps into the air above the rim.
  float fringe = d - (0.021 + 0.061 * lift) * power * (0.53 + curl + 1.13 * ripples);
  float wisp = smoothstep(-0.20, 0.51, curl + 0.65 * billow + 0.32 * ripples) * exp(-abs(fringe) * 205.0);
  vec3 vapor = ink * (aura + wisp * lift * (power + flare));
  if (d > 0.014) { return vec4(vapor, 0.0); }

  // Sweep folded sheets through the bowl. Their hot seams travel upward
  // while the outer silhouette stays anchored at the bottom.
  float bowl = 1.0 - smoothstep(-0.29, -0.025, p.y);
  float bend = 0.064 * sin(11.7 * p.y - 2.64 + 0.93 * draft);
  float meander = power * (0.053 * draft + 0.073 * billow + 0.022 * curl + 0.005 * ripples);
  float strand = q.x - bend + meander;
  float phase = strand * 20.6 + 0.51 * sin(14.0 * flow + 2.3 * billow);
  float fold = sin(phase);
  float seam = abs(fold + 0.14 * curl);
  float sheet = 0.25 * exp(-seam * 3.4) + 0.18 * exp(-seam * 35.0);
  float fine = sin(phase * 5.0 + 1.4 * curl + 0.68 * ripples);
  float border = abs(d + 0.035 + (0.025 * curl + 0.006 * ripples) * power);
  float streak = 0.24 * exp(-border * 47.0) + 0.17 * exp(-border * 285.0);
  float flame = 0.41 + 0.105 * fold + 0.07 * lift + 0.16 * billow + 0.079 * curl + 0.032 * fine;
  float root = abs(d + 0.018 + 0.035 * (1.0 + sin(14.0 * strand + p.y * 5.0)));
  float band = sheet * (1.0 - bowl * 0.63) + bowl * (0.09 + 0.36 * exp(-root * 172.0));
  float light = flame + band + streak + 0.33 * exp(-rim * 170.0) + flare * (0.40 + 0.18 * curl);
  float density = 1.0 - smoothstep(-0.005, 0.008, d);
  vec3 body = fireColor(light, ink) * (0.61 + 0.52 * power);
  return vec4(mix(vapor, body, density), density);
}

// Move the cell grid itself upward; each ember has a stable size and phase.
float sparks(vec2 p, float t, float scale) {
  float sway = 0.028 * sin(10.0 * p.y + 13.0 * p.x - t * 1.15);
  vec2 v = vec2(p.x + sway, p.y - t * 0.17) * scale;
  vec2 cell = floor(v);
  float seed = hashCell(cell);
  vec2 jitter = vec2(seed, hashCell(cell + vec2(7.32, 2.84)));
  vec2 delta = (fract(v) - vec2(0.12) - jitter * 0.76) * vec2(1.0, 0.54);
  float dist = length(delta) / (0.013 + 0.014 * seed);
  float fire = exp(-dist * dist) + 0.19 * exp(-0.65 * dist);
  return fire * smoothstep(-0.64, 1.0, sin((2.3 + 2.9 * seed) * t + seed * 52.0));
}

// Expand a small cloud of seeded cells from the contact point. Each spark
// stretches along its flight path without a particle buffer or a loop.
float scatterSparks(vec2 delta, float age, vec2 source) {
  float spread = 0.035 + 0.47 * age * (2.0 - age);
  vec2 cloud = (delta - vec2(0.0, age * (0.69 - 0.18 * age))) * (3.3 / spread);
  if (max(abs(cloud.x), abs(cloud.y)) > 4.0) { return 0.0; }
  vec2 cell = floor(cloud);
  float seed = hashCell(cell + source * 37.0);
  vec2 star = cell + vec2(0.18) + 0.64 * vec2(seed, hashCell(cell + vec2(4.1, 6.7)));
  vec2 axis = normalize(star + vec2(0.0, 2.2));
  vec2 offset = cloud - star;
  vec2 streak = offset - 0.61 * dot(offset, axis) * axis;
  float dist = length(streak) / (0.025 + 0.025 * seed);
  float life = (1.0 - smoothstep(2.0, 3.5, length(star))) * (1.0 - smoothstep(0.38 + 0.33 * seed, 1.0, age));
  return life * (1.6 * exp(-dist * dist) + 0.36 * exp(-0.68 * dist));
}

vec2 flamePoint(vec2 st) {
  return vec2((st.x - 0.5) * 1.44, (0.5 - st.y) * 1.12 + 0.08);
}

vec4 livingFlame(vec2 st, float t, float power, vec3 ink, float halo, float flecks,
               float tick, vec3 taps[12]) {
  vec2 p = flamePoint(st);
  float side = abs(p.x);
  // Use the full side and top margins for embers without rescaling the flame or taps.
  float reach = length(p / vec2(0.72, 0.64));
  float airFade = 1.0 - smoothstep(0.66, 1.0, reach);
  float radius = length(p);
  float aboveScreen = p.y + 0.38;
  vec3 rgb = vec3(0.0);
  if (halo > 0.0) {
    float air = 0.30 * exp(-radius * radius * 5.8) * smoothstep(-0.48, -0.25, p.y) * smoothstep(0.20, 0.35, radius);
    float glass = length(vec2(p.x, aboveScreen * 3.8));
    float contact = 0.82 * exp(-glass * 24.0);
    rgb = ink * (air + contact) * (0.45 + 0.75 * power);
  }
  if (flecks > 0.0 && power > 0.0) {
    float scatter = sparks(p, t, 11.0) + 0.83 * sparks(p + vec2(3.1), t * 1.63, 16.0);
    float emission = smoothstep(-0.34, -0.11, p.y) * smoothstep(0.25, 0.33, radius);
    rgb += (ink + vec3(0.28, 0.21, 0.11)) * scatter * emission * power;
  }
  // Taps are newest first. Each wake keeps rising on its own clock, even
  // when a new tap lands in the same place. Saturate the combined push.
  vec2 push = vec2(0.0);
  float cinders = 0.0;
  for (int i = 0; i < 12; i++) {
    vec3 tap = taps[i];
    float age = tick - tap.z;
    if (age >= 1.0) { break; }
    vec2 source = flamePoint(tap.xy);
    vec2 delta = p - source;
    vec2 wake = vec2(delta.x, (delta.y - age * 0.76) * 0.71);
    float width = 0.114 + 0.19 * age;
    float pulse = smoothstep(0.0, 0.064, age) * (1.0 - smoothstep(0.16, 0.93, age));
    float heat = pulse * exp(-dot(wake, wake) / (width * width));
    push += heat * vec2(0.49 * delta.x + 0.17 * source.x, 1.0);
    if (flecks > 0.0) {
      cinders += scatterSparks(delta, age, source + vec2(tap.z));
    }
  }
  push /= sqrt(1.0 + 1.56 * push.y * push.y);
  rgb += ink * (0.14 * halo * push.y) + mix(ink, vec3(1.0, 0.91, 0.72), 0.72) * cinders;
  vec4 flame = vec4(0.0);
  if (side < 0.48 && p.y > -0.46 && p.y < 0.60) {
    float thrust = 0.115 * smoothstep(-0.13, 0.19, p.y) * (1.0 - smoothstep(0.39, 0.60, p.y));
    float base = smoothstep(0.10, 0.30, -p.y);
    vec2 plume = p - push * vec2(1.0 - base, thrust);
    if (base > 0.0) {
      // Let the current climb from a fixed tip. Sampling across the width
      // bends each edge differently without rocking the whole mascot.
      float current = valueNoise(vec2(5.5 * p.x + 2.3, 11.0 * aboveScreen - 0.75 * t));
      float wave = sin(23.0 * aboveScreen - 1.4 * t + 0.4);
      float bend = 0.007 + power * (0.017 * wave + 0.021 * current);
      plume.x -= base * smoothstep(0.0, 0.07, aboveScreen) * bend;
      plume.y += (0.38 - 0.298) * base * exp(-20.0 * abs(plume.x));
    }
    float margin = max(side, -p.y);
    flame = burn(plume, t, power, ink, halo, push.y) * (1.0 - smoothstep(0.38, 0.46, margin));
  }

  // Preserve the original tip and phone-contact falloff on the plume. Only
  // exposed sky uses the wider, elliptical fade instead of the old canvas mask.
  float tip = 1.0 - smoothstep(0.53, 0.60, p.y);
  vec3 light = rgb * mix(airFade, tip, flame.a) + flame.rgb * tip;
  vec3 color = clamp(light, vec3(0.0), vec3(1.0));
  float top = mix(1.0, min(1.0, st.y / 0.10), flame.a);
  float bottom = min(1.0, (1.0 - st.y) / 0.11);

  // Premultiplied emission: keep the body solid, but never lay black over the sky.
  float alpha = max(flame.a * tip, max(color.r, max(color.g, color.b)));
  return vec4(color, alpha) * (top * bottom);
}

void main() {
  gl_FragColor = livingFlame(uv, seconds, 0.75, tint, 1.0, 1.0, 1.0 + seconds / 1.1, touches);
}
