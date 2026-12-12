(() => {
  const journey = document.querySelector('.journey');
  const reduced = matchMedia('(prefers-reduced-motion: reduce)');
  const roomy = matchMedia('(min-width: 51.01rem) and (min-height: 39rem), (max-width: 51rem) and (min-width: 20rem) and (min-height: 35.5rem)');
  const timelines = CSS.supports('(animation-timeline: scroll()) and (animation-range: 0% 100%) and (view-timeline: --story block)');
  const tip = document.querySelector('.tip');
  const conversation = document.querySelector('.conversation');
  const atlas = document.querySelector('.atlas');
  const switchView = document.querySelector('#switch-view');
  const city = document.querySelector('#city');
  const scene = document.querySelector('.scene');
  const origin = document.querySelector('.origin');
  const sunrise = document.querySelector('.sunrise');
  const buttons = document.querySelectorAll('.playback');
  const flame = new FlameScene(scene, reduced.matches);

  function playback(paused) {
    if (paused !== scene.classList.contains('paused')) flame.setPaused(paused);
    for (const button of buttons) {
      button.hidden = false;
      button.title = paused ? 'Play animation' : 'Pause animation';
      button.setAttribute('aria-label', button.title);
      button.querySelector('use').setAttribute('href', paused ? '#play' : '#pause');
    }
  }
  for (const button of buttons) {
    button.addEventListener('click', () => playback(!scene.classList.contains('paused')));
  }
  playback(reduced.matches);

  // Carry the single live canvas between the opening and closing scenes.
  function updateFlame() {
    flame.folded = pinned && pastLaunch && scene.parentNode === origin;
    flame.syncPlayback();
  }
  let pastLaunch = false;
  new IntersectionObserver(([entry]) => {
    const host = entry.isIntersecting ? sunrise : origin;
    if (scene.parentNode !== host) {
      host.append(scene);
      updateFlame();
    }
  }, { rootMargin: '120px 0px' }).observe(sunrise);

  function showMap(open, automatic = false) {
    conversation.hidden = open;
    atlas.hidden = !open;
    switchView.textContent = open ? 'View example chat' : 'Open star map';
    tip.hidden = false;
    tip.textContent = open ? 'Pick a city and slide through the night.' : 'Open the star map to try it.';
    if (automatic && !open) tip.textContent = 'Scroll to explore the finished sky map.';
  }
  switchView.hidden = false;
  switchView.addEventListener('click', () => showMap(atlas.hidden));

  // Manual view selection lasts for the visit to this chapter. Crossing the
  // opening again re-arms its chat-to-map reveal for the next pass.
  const launch = document.querySelector('.flame-range');
  const chat = document.querySelector('.chat-range');
  let pinned = false;
  const cues = new IntersectionObserver(entries => {
    for (const entry of entries) {
      if (entry.target === launch) {
        pastLaunch = !entry.isIntersecting;
        updateFlame();
        if (pinned && entry.isIntersecting) showMap(false, true);
      } else if (pinned && !entry.isIntersecting) {
        showMap(true);
      }
    }
  });

  // Older engines use the same keyframes, scrubbed by a negative delay.
  const hero = document.querySelector('.hero');
  let frame;
  function scrub() {
    frame ??= requestAnimationFrame(() => {
      frame = null;
      const progress = -journey.getBoundingClientRect().top / (journey.offsetHeight - hero.offsetHeight);
      journey.style.setProperty('--progress', Math.max(0, Math.min(1, progress)));
    });
  }

  function layout() {
    pinned = !reduced.matches && roomy.matches;
    journey.classList.toggle('pinned', pinned);
    cues.disconnect();
    if (pinned) {
      cues.observe(launch);
      cues.observe(chat);
      if (!timelines) {
        window.addEventListener('scroll', scrub, { passive: true });
        window.addEventListener('resize', scrub);
        scrub();
      }
    } else {
      window.removeEventListener('scroll', scrub);
      window.removeEventListener('resize', scrub);
      updateFlame();
      showMap(true);
    }
  }
  reduced.addEventListener('change', () => {
    playback(reduced.matches);
    layout();
  });
  roomy.addEventListener('change', layout);
  layout();

  // Keep the local example's permission scoped to this one edit.
  const choices = document.querySelector('.choices');
  const result = document.querySelector('.result');
  const log = document.querySelector('.log output');
  const extraCity = new Option('Reykjavík', 'reykjavik');
  let previousCity;
  choices.hidden = false;
  function selectCity(value) {
    city.value = value;
    city.dispatchEvent(new Event('change'));
  }
  for (const choice of choices.querySelectorAll('button')) {
    choice.addEventListener('click', () => {
      if (choice.value === 'approve') {
        previousCity = city.value;
        city.add(extraCity);
        selectCity(extraCity.value);
        log.value = 'Approved · Reykjavík added';
      } else {
        log.value = 'Declined · Map unchanged';
      }
      choices.hidden = true;
      result.hidden = false;
      result.querySelector('a').focus({ preventScroll: true });
    });
  }
  for (const link of document.querySelectorAll('a[href="#demo"]')) {
    link.addEventListener('click', () => showMap(true));
  }
  result.querySelector('button').addEventListener('click', () => {
    if (city.value === extraCity.value) selectCity(previousCity);
    extraCity.remove();
    log.value = log.defaultValue;
    result.hidden = true;
    choices.hidden = false;
    choices.querySelector('button').focus({ preventScroll: true });
  });
})();
