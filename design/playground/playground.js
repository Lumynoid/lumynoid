(() => {
  const form = document.querySelector('#controls');
  const controls = form.elements;
  const hex = document.querySelector('#hex');
  const swatches = form.querySelectorAll('[data-tint]');
  const devices = document.querySelector('.devices');
  const stage = document.querySelector('.stage');
  const hero = stage.querySelector('.hero');
  const playback = document.querySelector('#playback');
  const focus = document.querySelector('#focus');
  const narrow = matchMedia('(max-width: 51rem)');
  const reduced = matchMedia('(prefers-reduced-motion: reduce)');
  const switches = ['glow', 'embers', 'follow'];
  let paused = reduced.matches;
  let scene;

  function setIcon(button, symbol, name) {
    if (button.getAttribute('aria-label') === name) return;
    button.querySelector('use').setAttribute('href', `#${symbol}`);
    button.setAttribute('aria-label', name);
    button.title = name;
  }

  function setViewport(device) {
    devices.querySelector(`[value="${device}"]`).checked = true;
    stage.classList.toggle('fitted', narrow.matches !== (device === 'mobile'));
    fitHero();
  }

  function fitHero() {
    if (!stage.classList.contains('fitted')) {
      hero.removeAttribute('style');
      return;
    }
    const [width, height] = narrow.matches ? [1200, 660] : [390, 720];
    const fit = Math.min((stage.clientWidth - 30) / width, (stage.clientHeight - 32) / height, 1);
    hero.style.width = `${width}px`;
    hero.style.height = `${height}px`;
    hero.style.setProperty('--fit', fit);
  }

  function defaultViewport() {
    setViewport(narrow.matches ? 'mobile' : 'desktop');
  }

  devices.addEventListener('change', event => setViewport(event.target.value));
  narrow.addEventListener('change', defaultViewport);
  new ResizeObserver(fitHero).observe(stage);
  defaultViewport();

  function toggleFocus() {
    const expanded = document.body.classList.toggle('expanded');
    if (expanded) setIcon(focus, 'shrink', 'Exit preview (Esc)');
    else setIcon(focus, 'expand', 'Expand preview');
  }
  focus.addEventListener('click', toggleFocus);
  document.addEventListener('keydown', event => {
    if (event.key === 'Escape' && document.body.classList.contains('expanded')) toggleFocus();
  });

  function updateSlider(input, text) {
    const output = input.labels[0].querySelector('output');
    if (output.value === text) return;
    const progress = (input.valueAsNumber - input.min) / (input.max - input.min);
    input.style.setProperty('--progress', `${progress * 100}%`);
    input.setAttribute('aria-valuetext', text);
    output.value = text;
  }

  function apply() {
    const settings = {
      tint: controls.color.value,
      speed: controls.speed.valueAsNumber,
      intensity: controls.intensity.valueAsNumber,
      paused,
    };
    for (const name of switches) settings[name] = controls[name].checked;
    if (document.activeElement !== hex) hex.value = settings.tint.toUpperCase();
    for (const button of swatches) {
      button.setAttribute('aria-pressed', button.dataset.tint === settings.tint);
    }
    updateSlider(controls.speed, `${settings.speed.toFixed(1)}×`);
    updateSlider(controls.intensity, `${settings.intensity}%`);
    if (paused) setIcon(playback, 'play', 'Play animation');
    else setIcon(playback, 'pause', 'Pause animation');
    if (scene) scene.update(settings);
    else scene = new FlameScene(settings);
  }

  for (const button of swatches) {
    button.style.setProperty('--swatch', button.dataset.tint);
    button.addEventListener('click', () => {
      controls.color.value = button.dataset.tint;
      apply();
    });
  }
  form.addEventListener('input', event => {
    if (event.target === hex) {
      if (!/^#?[a-f\d]{6}$/i.test(hex.value)) return;
      controls.color.value = `#${hex.value.replace('#', '')}`;
    }
    apply();
  });
  hex.addEventListener('focus', () => hex.select());
  hex.addEventListener('blur', () => { hex.value = controls.color.value.toUpperCase(); });
  form.addEventListener('submit', event => {
    event.preventDefault();
    hex.blur();
  });
  form.addEventListener('reset', () => {
    paused = reduced.matches;
    if (location.hash) history.replaceState(null, '', location.pathname + location.search);
    // The native form restores its values after dispatching the reset event.
    requestAnimationFrame(apply);
  });
  playback.addEventListener('click', () => {
    paused = !paused;
    apply();
  });
  reduced.addEventListener('change', () => {
    paused = reduced.matches;
    apply();
  });

  // The URL contains only the look, not the viewer's device or motion preference.
  function loadLook() {
    const query = new URLSearchParams(location.hash.slice(1));
    const color = query.get('color');
    controls.color.value = /^[a-f\d]{6}$/i.test(color) ? `#${color}` : controls.color.defaultValue;
    for (const input of [controls.speed, controls.intensity]) {
      const value = query.get(input.name);
      input.value = value?.trim() && Number.isFinite(Number(value)) ? Number(value) : input.defaultValue;
    }
    for (const name of switches) controls[name].checked = query.get(name) !== 'off';
    apply();
  }
  window.addEventListener('hashchange', loadLook);
  loadLook();

  const copy = document.querySelector('#copy');
  const dialog = document.querySelector('dialog');
  let copiedTimer;
  copy.addEventListener('click', async () => {
    const url = new URL(location.href);
    const params = new URLSearchParams(new FormData(form));
    params.set('color', controls.color.value.slice(1));
    for (const name of switches) {
      if (controls[name].checked) params.delete(name);
      else params.set(name, 'off');
    }
    url.hash = params.toString();
    try {
      await navigator.clipboard.writeText(url.href);
    } catch {
      const field = dialog.querySelector('input');
      field.value = url.href;
      dialog.showModal();
      field.select();
      return;
    }
    clearTimeout(copiedTimer);
    copy.dataset.copied = '';
    setIcon(copy, 'check', 'Link copied');
    copy.querySelector('span').textContent = 'Copied';
    copiedTimer = setTimeout(() => {
      delete copy.dataset.copied;
      setIcon(copy, 'link', 'Copy link');
      copy.querySelector('span').textContent = 'Copy link';
    }, 1800);
  });
})();
