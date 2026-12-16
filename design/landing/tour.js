(() => {
  const menu = document.querySelector('#sections');
  const more = document.querySelector('[popovertarget="sections"]');
  const compact = matchMedia('(max-width: 51rem)');
  const nativeMenu = 'showPopover' in menu;

  function sizeMenu() {
    menu.toggleAttribute('popover', compact.matches);
    if (!nativeMenu) {
      menu.hidden = compact.matches;
      more.setAttribute('aria-expanded', 'false');
    }
    more.hidden = !compact.matches;
  }
  if (!nativeMenu) {
    more.addEventListener('click', () => {
      menu.hidden = !menu.hidden;
      more.setAttribute('aria-expanded', String(!menu.hidden));
    });
    menu.closest('nav').addEventListener('keydown', event => {
      if (compact.matches && event.key === 'Escape') {
        sizeMenu();
        more.focus();
      }
    });
  }
  menu.addEventListener('click', event => {
    if (!compact.matches || !event.target.closest('a')) return;
    if (nativeMenu) menu.hidePopover();
    else sizeMenu();
  });
  compact.addEventListener('change', sizeMenu);
  sizeMenu();

  const modes = document.querySelector('.modes');
  const tabs = Array.from(modes.querySelectorAll('button'));
  const examples = document.querySelectorAll('.example');
  function showExample(active) {
    for (const tab of tabs) {
      tab.setAttribute('aria-selected', String(tab === active));
      tab.tabIndex = tab === active ? 0 : -1;
    }
    for (const panel of examples) panel.hidden = panel.getAttribute('aria-labelledby') !== active.id;
  }
  for (const tab of tabs) {
    tab.addEventListener('click', () => showExample(tab));
    tab.addEventListener('keydown', event => {
      if (event.altKey || event.ctrlKey || event.metaKey) return;
      const i = tabs.indexOf(tab);
      const next = { ArrowLeft: (i + tabs.length - 1) % tabs.length, ArrowRight: (i + 1) % tabs.length, Home: 0, End: tabs.length - 1 }[event.key];
      if (next === undefined) return;
      event.preventDefault();
      showExample(tabs[next]);
      tabs[next].focus();
    });
  }
  modes.hidden = false;

  // Swap complete Android captures so the controls and their labels stay faithful to the app.
  function showCapture(link, name, description) {
    const img = link.querySelector('img');
    link.href = `art/screens/${name}.webp`;
    img.src = link.href;
    img.alt = description;
  }
  const citation = document.querySelector('.source-check');
  const webResult = document.querySelector('[aria-labelledby="browse-tab"] .capture:last-child');
  const answerDescription = webResult.querySelector('img').alt;
  citation.addEventListener('toggle', () => {
    if (citation.open) showCapture(webResult, 'citation', 'Lumynoid checks the full NASA Science URL before opening it externally.');
    else showCapture(webResult, 'browse', answerDescription);
  });

  const cadence = document.querySelector('.cadence');
  const editor = document.querySelector('[aria-labelledby="schedule-tab"] .capture:last-child');
  const nextReport = document.querySelector('#next-report');
  const dayFormat = new Intl.DateTimeFormat('en-GB', { weekday: 'short', day: 'numeric', month: 'short', timeZone: 'Asia/Jakarta' });
  function previewSchedule() {
    const choice = cadence.querySelector(':checked');
    const repeat = choice.value;
    showCapture(editor, repeat, `Android schedule editor: ${choice.labels[0].textContent} at noon GMT, 7 PM in Jakarta.`);
    // Jakarta is UTC+7 year-round, so its evening report always runs at noon UTC.
    const now = Date.now();
    const run = new Date(now);
    run.setUTCHours(12, 0, 0, 0);
    const upcoming = [];
    while (upcoming.length < 2) {
      const weekend = run.getUTCDay() === 0 || run.getUTCDay() === 6;
      if (run > now && (repeat === 'everyday' || weekend === (repeat === 'weekends'))) upcoming.push(dayFormat.format(run));
      run.setUTCDate(run.getUTCDate() + 1);
    }
    nextReport.value = `Next: ${upcoming.join(' · ')}`;
  }
  cadence.addEventListener('change', previewSchedule);
  previewSchedule();

  const viewer = document.querySelector('#viewer');
  const heading = document.querySelector('#viewer-title');
  const screenshotTitle = heading.textContent;
  const contents = viewer.querySelector('.viewer-content');
  viewer.addEventListener('close', () => {
    // A queued close event can arrive after another screenshot has opened.
    if (!viewer.open) contents.replaceChildren();
  });
  for (const link of document.querySelectorAll('.capture, .hub, .setup-shot, #try-moon, #watch-video')) {
    link.addEventListener('click', event => {
      if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey || !viewer.showModal) return;
      event.preventDefault();
      let media;
      if (link.id === 'try-moon') {
        media = document.createElement('iframe');
        media.title = 'Interactive lunar calendar for December 2026';
        media.setAttribute('sandbox', 'allow-scripts');
        heading.textContent = 'Moon Dial · Live example';
      } else if (link.id === 'watch-video') {
        media = document.createElement('video');
        media.controls = true;
        media.setAttribute('playsinline', '');
        // The size attributes keep the 16:9 box before the first frame arrives.
        media.width = 1920;
        media.height = 1080;
        media.poster = 'video/poster.webp';
        heading.textContent = 'Lumynoid · Launch video';
      } else {
        media = new Image(780, 1547);
        media.alt = link.querySelector('img')?.alt || 'Available AI providers on Lumynoid’s setup screen.';
        heading.textContent = screenshotTitle;
      }
      media.src = link.href;
      contents.replaceChildren(media);
      viewer.showModal();
      // Play inside the click so the browser allows sound. Closing the viewer removes the video, which stops it.
      if (media instanceof HTMLVideoElement) media.play().catch(() => {});
    });
  }

  const networks = document.querySelector('.networks');
  const lumy = document.querySelector('.hub img');
  const signal = document.querySelector('#signal-path');
  const panels = document.querySelectorAll('.provider-info > div');
  for (const node of networks.querySelectorAll('label')) {
    const [x, y] = node.dataset.point.split(' ');
    node.style.setProperty('--x', `${x / 6}%`);
    node.style.setProperty('--y', `${y / 5}%`);
  }
  function chooseProvider() {
    const selected = networks.querySelector(':checked');
    for (const panel of panels) panel.hidden = panel.id !== `${selected.value}-info`;
    signal.setAttribute('d', `M300 250L${selected.labels[0].dataset.point}`);
  }
  networks.addEventListener('change', () => {
    chooseProvider();
    if (matchMedia('(prefers-reduced-motion: no-preference)').matches) {
      signal.animate([{ strokeDashoffset: 1 }, { strokeDashoffset: 0 }], { duration: 500, easing: 'ease-out' });
      lumy.animate([{ transform: 'scale(1)' }, { transform: 'translateY(-9%) rotate(8deg)' }, { transform: 'scale(1)' }], 420);
    }
  });
  chooseProvider();
  networks.hidden = false;
})();
