// WebGL accepts the packed array directly. Shaders.com binds numeric props
// individually, so assemble the same array in its paint function.
function tapProps(taps) {
  const props = {};
  for (let i = 0; i < taps.length; i++) props[`tap${i}`] = taps[i];
  return props;
}

// The Shaders.com paint function works in linear light. The local shader
// writes the same sRGB values directly into its default framebuffer.
async function createSurface(canvas, props, onReady, onError) {
  if (!await navigator.gpu.requestAdapter()) return;
  const { createShader, defineShader, wgsl } = await import(
    'https://cdn.jsdelivr.net/npm/shaders@5.0.1/dist/js/bundle.js'
  );
  const fields = {};
  const vectors = [];
  for (let i = 0; i < flareCount * 3; i += 3) {
    const names = [`tap${i}`, `tap${i + 1}`, `tap${i + 2}`];
    for (const name of names) fields[name] = { default: 0 };
    vectors.push(`vec3f(${names.join(', ')})`);
  }
  const flame = defineShader({
    name: 'LivingFlame',
    animatedTime: { speed: 'speed' },
    props: {
      speed: { default: 1 }, startTime: { default: 0 }, power: { default: 0.75 },
      red: { default: 1 }, green: { default: 0.36 }, blue: { default: 0.6 },
      halo: { default: 1 }, flecks: { default: 1 },
      tick: { default: 1 }, ...fields,
    },
    helpers: wgsl(flameShader),
    paint: wgsl`
      let hits = array<vec3f, ${flareCount}>(${vectors.join(', ')});
      let rgb = livingFlame(uv, time + startTime, power, vec3f(red, green, blue), halo, flecks, tick, hits);
      return vec4f(pow(rgb, vec3f(2.2)), 1.0);
    `,
  });
  return createShader(canvas, {
    components: [{ type: flame.name, id: 'flame', props: props() }],
  }, { components: [flame], colorSpace: 'srgb', disableTelemetry: true, onReady, onError });
}

// The field only uses explicitly typed declarations and arithmetic shared by
// WGSL and GLSL ES. Translate declarations, not the actual shading math.
function glslField(source) {
  return source
    .replace(/fn (\w+)\(([^)]*)\) -> (\w+)/g, '$3 $1($2)')
    .replace(/(\w+): array<vec3f, (\d+)>/g, 'vec3 $1[$2]')
    .replace(/var (\w+): i32\b/g, 'int $1')
    .replace(/\b(?:(?:let|var) )?(\w+): (f32|vec[234]f)\b/g, '$2 $1')
    .replace(/\bf32\b/g, 'float')
    .replace(/\bvec([234])f\b/g, 'vec$1');
}

function localSurface(canvas) {
  const gl = canvas.getContext('webgl2', { antialias: false, depth: false, powerPreference: 'low-power' });
  if (!gl) return null;
  const program = gl.createProgram();
  function attach(type, source) {
    const shader = gl.createShader(type);
    gl.shaderSource(shader, source);
    gl.compileShader(shader);
    gl.attachShader(program, shader);
    gl.deleteShader(shader);
  }
  // One oversized triangle covers the viewport without any geometry buffers.
  attach(gl.VERTEX_SHADER, `#version 300 es
    out vec2 uv;
    void main() {
      vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
      uv = vec2(p.x, 1.0 - p.y);
      gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
    }
  `);
  attach(gl.FRAGMENT_SHADER, `#version 300 es
    precision highp float;
    in vec2 uv;
    uniform vec3 tint;
    uniform vec2 animation;
    uniform vec3 taps[${flareCount}];
    uniform float intensity, glow, embers;
    out vec4 pixel;
    ${glslField(flameShader)}
    void main() {
      pixel = vec4(livingFlame(uv, animation.x, intensity, tint, glow, embers, animation.y, taps), 1.0);
    }
  `);
  gl.linkProgram(program);
  if (!gl.getProgramParameter(program, gl.LINK_STATUS)) {
    console.error('WebGL flame:', gl.getProgramInfoLog(program),
      gl.getAttachedShaders(program).map(shader => gl.getShaderInfoLog(shader)).join('\n'));
    gl.deleteProgram(program);
    return null;
  }
  gl.useProgram(program);
  const tint = gl.getUniformLocation(program, 'tint');
  const intensity = gl.getUniformLocation(program, 'intensity');
  const glow = gl.getUniformLocation(program, 'glow');
  const embers = gl.getUniformLocation(program, 'embers');
  const taps = gl.getUniformLocation(program, 'taps[0]');
  const animation = gl.getUniformLocation(program, 'animation');
  return {
    setTaps(values) {
      gl.uniform3fv(taps, values);
    },
    update({ red, green, blue, power, halo, flecks }) {
      gl.uniform3f(tint, red, green, blue);
      gl.uniform1f(intensity, power);
      gl.uniform1f(glow, halo);
      gl.uniform1f(embers, flecks);
    },
    resize(width, height) {
      const scale = Math.min(devicePixelRatio, 1.5, 1080 / width);
      canvas.width = Math.round(width * scale);
      canvas.height = Math.round(height * scale);
      gl.viewport(0, 0, canvas.width, canvas.height);
    },
    draw(seconds, { tick }) {
      gl.uniform2f(animation, seconds, tick);
      gl.drawArrays(gl.TRIANGLES, 0, 3);
    },
  };
}

// A device can accept a WebGPU submission but fail to present it. Probe only
// the first frame, never the animation loop. The flame is never a solid color.
function hasFlame(canvas) {
  const sample = document.createElement('canvas');
  sample.width = sample.height = 16;
  const ctx = sample.getContext('2d');
  ctx.drawImage(canvas, 0, 0, 16, 16);
  const pixels = new Uint32Array(ctx.getImageData(0, 0, 16, 16).data.buffer);
  return pixels.some(pixel => pixel !== pixels[0]);
}

class FlameScene {
  root = document.querySelector('.scene');
  eyes = this.root.querySelector('.eyes');
  stoke = this.root.querySelector('.stoke');
  taps = new Float32Array(flareCount * 3);
  flareClock = { tick: 1 };
  canvas = this.root.querySelector('#shader');
  fallback = this.root.querySelector('#local-flame');
  local = localSurface(this.fallback);
  visible = false;
  clock = 0;
  running = false;

  constructor(settings) {
    const hero = this.root.closest('.hero');
    hero.addEventListener('pointermove', event => {
      if (!this.settings.follow || !this.running || this.grip?.moved) return;
      const bounds = this.root.getBoundingClientRect();
      const x = Math.tanh((event.clientX - bounds.left) / bounds.width * 2 - 1);
      const y = Math.tanh((event.clientY - bounds.top) / bounds.height * 2 - 1);
      this.eyes.style.transform = `translate(${x * 17}%, ${y * 23}%)`;
    });
    const center = () => { this.eyes.style.transform = ''; };
    hero.addEventListener('pointerleave', center);
    hero.addEventListener('pointercancel', center);
    this.bindGestures();
    this.fallback.addEventListener('webglcontextlost', event => {
      event.preventDefault();
      this.local = null;
      this.syncPlayback();
    });
    this.fallback.addEventListener('webglcontextrestored', () => {
      this.local = localSurface(this.fallback);
      this.local?.update(this.props);
      this.local?.setTaps(this.taps);
      this.resize();
    });
    this.update(settings);
    new ResizeObserver(() => this.resize()).observe(this.fallback.parentElement);
    new IntersectionObserver(([entry]) => {
      this.visible = entry.isIntersecting;
      this.syncPlayback();
    }).observe(this.root);
    document.addEventListener('visibilitychange', () => this.syncPlayback());
  }

  bindGestures() {
    const button = this.stoke;
    button.addEventListener('pointerdown', event => {
      if (!event.isPrimary || event.button !== 0 || this.grip) return;
      button.setPointerCapture(event.pointerId);
      this.grip = {
        id: event.pointerId, startX: event.clientX, startY: event.clientY, moved: false,
        area: this.canvas.parentElement.getBoundingClientRect(),
      };
    });
    button.addEventListener('pointermove', event => {
      const grip = this.grip;
      if (event.pointerId !== grip?.id) return;
      if (!grip.moved && Math.hypot(event.clientX - grip.startX, event.clientY - grip.startY) < 4) return;
      grip.x = (event.clientX - grip.area.left) / grip.area.width;
      grip.y = (event.clientY - grip.area.top) / grip.area.height;
      if (!grip.moved) {
        grip.moved = true;
        button.classList.add('dragging');
      } else if (Math.hypot(grip.x - this.taps[0], grip.y - this.taps[1]) < 0.1) {
        return;
      }
      // A quick swipe can cross the flame between two timed bursts.
      this.burst(grip.x, grip.y);
    });
    button.addEventListener('pointerup', event => {
      if (event.pointerId !== this.grip?.id) return;
      const { moved, area } = this.grip;
      if (!moved) this.burst((event.clientX - area.left) / area.width, (event.clientY - area.top) / area.height);
      this.release();
    });
    const cancel = event => {
      if (event.pointerId === this.grip?.id) this.release();
    };
    button.addEventListener('pointercancel', cancel);
    button.addEventListener('lostpointercapture', cancel);
    window.addEventListener('blur', () => this.release());
    // Pointer activation was handled on release. Native keyboard and
    // assistive activation have no coordinates and stoke the center.
    button.addEventListener('click', event => {
      if (event.detail === 0) this.burst(0.5, 0.5);
    });
    const spots = { ArrowLeft: [0.38, 0.5], ArrowRight: [0.62, 0.5], ArrowUp: [0.5, 0.31], ArrowDown: [0.5, 0.71] };
    button.addEventListener('keydown', event => {
      const spot = spots[event.key];
      if (!spot || this.grip || event.altKey || event.metaKey || event.ctrlKey) return;
      event.preventDefault();
      if (!event.repeat || this.flareClock.tick - this.taps[2] >= 0.1) this.burst(...spot);
    });
  }

  release() {
    if (!this.grip) return;
    const { id, moved } = this.grip;
    this.grip = null;
    if (this.stoke.hasPointerCapture(id)) this.stoke.releasePointerCapture(id);
    if (moved) this.stoke.classList.remove('dragging');
  }

  burst(x, y) {
    // A packed, newest-first history lets the shader skip all expired taps.
    this.taps.copyWithin(3, 0);
    this.taps[0] = x;
    this.taps[1] = y;
    this.taps[2] = this.flareClock.tick;
    this.local?.setTaps(this.taps);
    this.gpu?.update('flame', tapProps(this.taps));
    if (this.inputTime == null) {
      this.inputTime = performance.now();
      this.frame ??= requestAnimationFrame(this.draw);
    }
  }

  advanceInput() {
    const now = performance.now();
    this.flareClock.tick += (now - this.inputTime) / 1100;
    this.inputTime = now;
    // Keep emitting during slow drags and holds, even without pointer events.
    // Releasing stops emission, not existing sparks.
    const age = this.flareClock.tick - this.taps[2];
    if (this.grip?.moved && age >= 0.1) this.burst(this.grip.x, this.grip.y);
    else if (age >= 1) this.inputTime = null;
    this.gpu?.update('flame', this.flareClock);
  }

  async enableGPU() {
    this.gpuRequested = true;
    this.canvas.hidden = false;
    const useLocal = () => {
      this.gpu?.destroy();
      this.gpu = null;
      this.ready = false;
      this.canvas.hidden = true;
      this.syncPlayback();
    };
    const show = () => {
      if (!hasFlame(this.canvas)) return useLocal();
      this.ready = true;
      this.syncPlayback();
    };
    try {
      const uniforms = () => ({ ...this.props, ...this.flareClock, ...tapProps(this.taps) });
      const gpu = await createSurface(this.canvas, () => ({
        ...uniforms(), startTime: this.seconds(),
      }), show, useLocal);
      if (!gpu || this.canvas.hidden || gpu.getFailureReason()) {
        gpu?.destroy();
        useLocal();
        return;
      }
      this.gpu = gpu;
      gpu.update('flame', uniforms());
      this.syncPlayback();
    } catch (error) {
      console.warn('WebGPU unavailable; using the local shader.', error);
      useLocal();
    }
  }

  resize() {
    const { clientWidth, clientHeight } = this.fallback.parentElement;
    if (clientWidth && clientHeight) this.local?.resize(clientWidth, clientHeight);
    this.syncPlayback();
  }

  update(settings) {
    const previous = this.settings;
    this.clock = this.seconds();
    this.started = performance.now();
    this.settings = settings;
    const { tint, intensity, glow, embers, follow, speed, paused } = settings;
    const rgb = parseInt(tint.slice(1), 16);
    const red = (rgb >> 16) / 255;
    const green = ((rgb >> 8) & 255) / 255;
    const blue = (rgb & 255) / 255;
    if (previous?.tint !== tint) {
      const brightness = 0.2126 * red + 0.7152 * green + 0.0722 * blue;
      const lighten = brightness < 0.5 ? (0.5 - brightness) / (1 - brightness) : 0;
      const root = document.documentElement.style;
      root.setProperty('--tint', tint);
      root.setProperty('--accent', `color-mix(in srgb, ${tint}, white ${lighten * 100}%)`);
    }
    this.root.classList.toggle('paused', paused);
    if (!follow) this.eyes.style.transform = '';
    this.props = {
      red, green, blue, power: intensity / 100, halo: Number(glow), flecks: Number(embers),
      speed: paused || !intensity ? 0 : speed,
    };
    this.local?.update(this.props);
    // Stop the engine loop before updating a still frame so Shaders.com
    // schedules the uniform changes as a single redraw.
    this.syncPlayback();
    this.gpu?.update('flame', this.props);
  }

  seconds() {
    if (!this.running) return this.clock;
    return this.clock + (performance.now() - this.started) * this.settings.speed / 1000;
  }

  syncPlayback() {
    const visible = this.visible && !document.hidden;
    const moving = visible && this.props.speed > 0;
    if (moving !== this.running) {
      this.clock = this.seconds();
      this.started = performance.now();
      if (this.inputTime != null) this.inputTime = this.started;
      this.running = moving;
    }
    if (visible && (moving || !this.local) && !this.gpuRequested && navigator.gpu && location.protocol !== 'file:') {
      this.enableGPU();
    }
    // Don't replace a paused frame when the optional renderer finishes loading.
    const useGPU = this.ready && (moving || !this.local || this.fallback.hidden);
    this.fallback.hidden = Boolean(useGPU);
    this.canvas.style.opacity = useGPU ? '1' : '0';
    this.root.classList.toggle('unavailable', !this.local && !useGPU);
    this.stoke.disabled = !moving || (!this.local && !useGPU);
    if (this.stoke.disabled) this.release();
    if (this.ready) {
      if (moving) this.gpu?.resume();
      else this.gpu?.pause();
    }
    if (this.frame) cancelAnimationFrame(this.frame);
    this.frame = null;
    if (visible) this.draw();
  }

  draw = () => {
    // Gestures use real time regardless of playback speed. Pause freezes both.
    if (this.running && this.inputTime != null) this.advanceInput();
    const local = !this.fallback.hidden && this.local;
    if (local) local.draw(this.seconds(), this.flareClock);
    this.frame = this.running && (local || this.inputTime != null) ? requestAnimationFrame(this.draw) : null;
  };
}
