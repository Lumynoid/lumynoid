(() => {
  'use strict';

  const canvas = document.getElementById('sky');
  if (!canvas) return;
  const ctx = canvas.getContext('2d');
  if (!ctx) return;
  const city = document.getElementById('city');
  const hour = document.getElementById('hour');
  const clock = document.getElementById('clock');
  const date = document.getElementById('night-date');
  const visibleStars = document.getElementById('visible-stars');
  const statusTime = document.querySelector('.status span');

  const DEG = Math.PI / 180;
  const TAU = 2 * Math.PI;
  const SIZE = 720;
  const CENTER = SIZE / 2;
  const HORIZON = 309;
  const NIGHT = Date.UTC(2026, 11, 12);
  const J2000 = Date.UTC(2000, 0, 1, 12);
  const DAY = 86_400_000;
  // Civil offsets are specific to the displayed night, including summer time in Sydney.
  const locations = {
    jakarta: { name: 'Jakarta', lat: -6.2088, lon: 106.8456, utcOffset: 7 },
    tokyo: { name: 'Tokyo', lat: 35.6762, lon: 139.6503, utcOffset: 9 },
    london: { name: 'London', lat: 51.5074, lon: -0.1278, utcOffset: 0 },
    sydney: { name: 'Sydney', lat: -33.8688, lon: 151.2093, utcOffset: 11 },
    reykjavik: { name: 'Reykjavík', lat: 64.1466, lon: -21.9426, utcOffset: 0 },
  };
  const dateFormat = new Intl.DateTimeFormat('en-GB', {
    timeZone: 'UTC', day: 'numeric', month: 'short', year: 'numeric',
  });
  const clockFormat = new Intl.DateTimeFormat('en-GB', {
    timeZone: 'UTC', hourCycle: 'h23', hour: '2-digit', minute: '2-digit',
  });
  const labelFont = '600 28px Geist, sans-serif';
  const compassFont = '400 26px "Geist Mono", monospace';
  const palette = [
    [-0.12, '177,196,255'], [0.15, '208,221,255'], [0.42, '238,236,255'],
    [0.72, '255,237,203'], [1.16, '255,210,166'], [Infinity, '255,170,141'],
  ];

  // IAU 1976 precession, J2000 equator to the mean equator of the displayed night.
  const century = (NIGHT - J2000) / DAY / 36525;
  const zeta = ((2306.2181 + (0.30188 + 0.017998 * century) * century) * century / 3600) * DEG;
  const z = ((2306.2181 + (1.09468 + 0.018203 * century) * century) * century / 3600) * DEG;
  const theta = ((2004.3109 - (0.42665 + 0.041833 * century) * century) * century / 3600) * DEG;
  const cosZ = Math.cos(z);
  const sinZ = Math.sin(z);
  const cosTheta = Math.cos(theta);
  const sinTheta = Math.sin(theta);

  function equatorialVector(ra, dec) {
    const alpha = ra * DEG + zeta;
    const delta = dec * DEG;
    const x = Math.cos(delta) * Math.cos(alpha);
    const y = Math.cos(delta) * Math.sin(alpha);
    const north = Math.sin(delta);
    const rotated = cosTheta * x - sinTheta * north;
    return {
      x: cosZ * rotated - sinZ * y,
      y: sinZ * rotated + cosZ * y,
      z: sinTheta * x + cosTheta * north,
      east: 0, north: 0, up: 0,
    };
  }

  const galacticPole = equatorialVector(192.85948, 27.12825);
  const byHip = new Map();
  const stars = nightAtlasCatalog.stars.map(([hip, ra, dec, mag, bv, name]) => {
    const star = equatorialVector(ra, dec);
    const light = Math.max(0.08, Math.min(1, (4.85 - mag) / 5.3));
    const [, color] = palette.find(([limit]) => (bv ?? 0.28) < limit);
    Object.assign(star, {
      name, color, light, mag,
      radius: 1.02 + light * (1.6 + 1.35 * light),
      ink: `rgba(${color},${0.55 + 0.45 * light})`,
      screenX: 0, screenY: 0,
    });
    byHip.set(hip, star);
    return star;
  });
  const figures = nightAtlasCatalog.figures.map(paths => paths.map(path => path.map(hip => byHip.get(hip))));

  function skyRotation(location, utcMs) {
    const days = (utcMs - J2000) / DAY;
    const t = days / 36525;
    const gmst = 280.46061837 + 360.98564736629 * days + (0.000387933 - t / 38710000) * t * t;
    const localSidereal = ((gmst + location.lon) % 360) * DEG;
    const sinSidereal = Math.sin(localSidereal);
    const cosSidereal = Math.cos(localSidereal);
    const sinLat = Math.sin(location.lat * DEG);
    const cosLat = Math.cos(location.lat * DEG);
    return function orient(point) {
      const meridian = cosSidereal * point.x + sinSidereal * point.y;
      point.east = cosSidereal * point.y - sinSidereal * point.x;
      point.north = cosLat * point.z - sinLat * meridian;
      point.up = sinLat * point.z + cosLat * meridian;
    };
  }

  function smoothNoise(x, y) {
    const ix = Math.floor(x);
    const iy = Math.floor(y);
    const dx = x - ix;
    const dy = y - iy;
    const u = dx * dx * (3 - 2 * dx);
    const v = dy * dy * (3 - 2 * dy);
    const a = grain(ix, iy);
    const b = grain(ix, iy + 1);
    const top = a + (grain(ix + 1, iy) - a) * u;
    const bottom = b + (grain(ix + 1, iy + 1) - b) * u;
    return top + (bottom - top) * v;
  }

  function grain(x, y) {
    let hash = Math.imul(x + 37, 0x85ebca6b) ^ Math.imul(y + 191, 0xc2b2ae35);
    hash = Math.imul(hash ^ (hash >>> 16), 0x9e3779b1);
    return ((hash ^ (hash >>> 13)) >>> 0) / 0x100000000;
  }

  function buildAtmosphere() {
    const field = document.createElement('canvas');
    const side = 192;
    field.width = field.height = side;
    const context = field.getContext('2d');
    const image = context.createImageData(side, side);
    const pixels = image.data;
    const samples = new Float32Array(side * side * 5);
    const base = new Uint8Array(side * side * 3);
    for (let row = 0; row < side; row++) {
      const y = 1 - (2 * row + 1) / side;
      for (let col = 0; col < side; col++) {
        const x = 1 - (2 * col + 1) / side;
        const r2 = x * x + y * y;
        const scale = 2 / (1 + r2);
        const cloud = smoothNoise(x * 3.1 + 9, y * 3.1 + 13);
        const dust = smoothNoise(x * 9.3 + 22, y * 9.3 + 19);
        const grainValue = grain(col, row) - 0.5;
        const lens = Math.max(0, 1 - r2 * 0.92);
        const flare = Math.exp(-((x + 0.34) ** 2 * 1.2 + (y - 0.35) ** 2 * 2));
        const i = row * side + col;
        const j = i * 5;
        // Inverse stereographic projection: sky ray for each texture sample.
        samples[j] = x * scale;
        samples[j + 1] = y * scale;
        samples[j + 2] = scale - 1;
        samples[j + 3] = (0.32 + cloud * 0.57 + dust * 0.33) * (0.4 + 0.6 * lens);
        samples[j + 4] = dust - 0.5;
        base[i * 3] = 8 + 10 * lens + 4 * cloud + 3 * grainValue;
        base[i * 3 + 1] = 7 + 9 * lens + 5 * flare + 3 * grainValue;
        base[i * 3 + 2] = 17 + 22 * lens + 15 * flare + 4 * grainValue;
        pixels[i * 4 + 3] = 255;
      }
    }
    return function drawAtmosphere() {
      const { east, north, up } = galacticPole;
      for (let i = 0, j = 0, k = 0, p = 0; i < side * side; i++, j += 5, k += 3, p += 4) {
        const plane = samples[j] * east + samples[j + 1] * north + samples[j + 2] * up;
        const band = Math.max(0, 1 - Math.abs(plane + 0.035 * samples[j + 4]) * 3.5);
        const rift = Math.min(1, 0.54 + 9 * Math.abs(plane - 0.06 * samples[j + 4]));
        const glow = band * band * rift * samples[j + 3];
        pixels[p] = base[k] + 44 * glow;
        pixels[p + 1] = base[k + 1] + 27 * glow;
        pixels[p + 2] = base[k + 2] + 70 * glow;
      }
      context.putImageData(image, 0, 0);
      ctx.drawImage(field, CENTER - HORIZON, CENTER - HORIZON, 2 * HORIZON, 2 * HORIZON);
    };
  }

  let drawAtmosphere;

  function circle(radius) {
    ctx.beginPath();
    ctx.arc(CENTER, CENTER, radius, 0, TAU);
  }

  function drawGrid() {
    ctx.beginPath();
    for (const altitude of [30, 60]) {
      const radius = HORIZON * Math.tan((90 - altitude) * DEG / 2);
      ctx.moveTo(CENTER + radius, CENTER);
      ctx.arc(CENTER, CENTER, radius, 0, TAU);
    }
    ctx.moveTo(CENTER - 9, CENTER);
    ctx.lineTo(CENTER + 9, CENTER);
    ctx.moveTo(CENTER, CENTER - 9);
    ctx.lineTo(CENTER, CENTER + 9);
    ctx.lineWidth = 1.2;
    ctx.strokeStyle = 'rgba(186,178,231,.22)';
    ctx.stroke();
    ctx.beginPath();
    for (let i = 0; i < 8; i++) {
      const a = i * TAU / 8;
      const x = Math.sin(a);
      const y = Math.cos(a);
      ctx.moveTo(CENTER + x * (HORIZON - 21), CENTER + y * (HORIZON - 21));
      ctx.lineTo(CENTER + x * HORIZON, CENTER + y * HORIZON);
    }
    ctx.stroke();
  }

  function drawBezel() {
    circle(351);
    ctx.fillStyle = '#0e0b19';
    ctx.fill();
    ctx.strokeStyle = '#50435f';
    ctx.lineWidth = 1.5;
    ctx.stroke();
    circle(345);
    ctx.strokeStyle = '#302439';
    ctx.lineWidth = 1;
    ctx.stroke();
    for (let step = 0; step < 2; step++) {
      ctx.beginPath();
      for (let i = 0; i < 72; i++) {
        if (i % 18 === 0 || (i % 3 === 0) !== (step === 1)) continue;
        const angle = TAU * i / 72;
        const x = Math.sin(angle);
        const y = Math.cos(angle);
        const start = step === 1 ? 332 : 338;
        ctx.moveTo(CENTER + x * start, CENTER + y * start);
        ctx.lineTo(CENTER + x * 344, CENTER + y * 344);
      }
      ctx.strokeStyle = step === 1 ? '#776587' : '#4a3e60';
      ctx.stroke();
    }
    ctx.font = compassFont;
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillStyle = '#d9c8e8';
    // East is on the left when facing north and looking up at the celestial sphere.
    ctx.fillText('N', CENTER, CENTER - 328);
    ctx.fillText('E', CENTER - 329, CENTER);
    ctx.fillText('S', CENTER, CENTER + 330);
    ctx.fillText('W', CENTER + 329, CENTER);
  }

  function drawFigures() {
    for (let tone = 0; tone < 2; tone++) {
      ctx.beginPath();
      for (let i = tone; i < figures.length; i += 2) {
        for (const path of figures[i]) {
          for (let j = 1; j < path.length; j++) {
            const a = path[j - 1];
            const b = path[j];
            if (a.up <= 0 && b.up <= 0) continue;
            // Clip the great-circle segment in 3D before projecting. Normalized
            // linear interpolation traces the arc without per-sample trig.
            const lo = a.up < 0 ? a.up / (a.up - b.up) : 0;
            const hi = b.up < 0 ? a.up / (a.up - b.up) : 1;
            for (let k = 0; k <= 4; k++) {
              const t = lo + (hi - lo) * k / 4;
              const east = a.east + t * (b.east - a.east);
              const north = a.north + t * (b.north - a.north);
              const up = a.up + t * (b.up - a.up);
              const scale = HORIZON / (Math.hypot(east, north, up) + up);
              const x = CENTER - scale * east;
              const y = CENTER - scale * north;
              if (k === 0) ctx.moveTo(x, y);
              else ctx.lineTo(x, y);
            }
          }
        }
      }
      ctx.lineWidth = 1.8;
      ctx.strokeStyle = tone === 0 ? 'rgba(174,168,253,.53)' : 'rgba(230,151,220,.51)';
      ctx.stroke();
    }
  }

  function drawBloom(star, x, y) {
    const size = 5 + star.light * 22;
    const halo = ctx.createRadialGradient(x, y, 0, x, y, size);
    halo.addColorStop(0, `rgba(${star.color},${0.43 * star.light})`);
    halo.addColorStop(0.24, `rgba(${star.color},${0.20 * star.light})`);
    halo.addColorStop(0.55, `rgba(${star.color},${0.055 * star.light})`);
    halo.addColorStop(1, `rgba(${star.color},0)`);
    ctx.fillStyle = halo;
    ctx.fillRect(x - size, y - size, 2 * size, 2 * size);
    if (star.mag > 1.35) return;

    const arm = 7 + star.light * 12;
    ctx.beginPath();
    ctx.moveTo(x - arm * 0.78, y);
    ctx.lineTo(x - 1.15, y - 1.15);
    ctx.lineTo(x, y - arm);
    ctx.lineTo(x + 1.15, y - 1.15);
    ctx.lineTo(x + arm * 0.78, y);
    ctx.lineTo(x + 1.15, y + 1.15);
    ctx.lineTo(x, y + arm);
    ctx.lineTo(x - 1.15, y + 1.15);
    ctx.closePath();
    ctx.fillStyle = 'rgba(255,239,221,.61)';
    ctx.fill();
  }

  function drawStars() {
    let count = 0;
    for (const star of stars) {
      if (star.up <= 0) continue;
      count++;
      const scale = HORIZON / (1 + star.up);
      const x = star.screenX = CENTER - scale * star.east;
      const y = star.screenY = CENTER - scale * star.north;
      if (star.mag < 2.85) drawBloom(star, x, y);
      ctx.beginPath();
      ctx.arc(x, y, star.radius, 0, TAU);
      ctx.fillStyle = star.ink;
      ctx.fill();
      if (star.mag > 1.35) continue;
      ctx.beginPath();
      ctx.arc(x, y, star.radius * 0.65, 0, TAU);
      ctx.fillStyle = '#fff5e7';
      ctx.fill();
    }
    return count;
  }

  function drawLabels() {
    ctx.font = labelFont;
    ctx.textAlign = 'left';
    ctx.textBaseline = 'middle';
    ctx.lineWidth = 5;
    ctx.lineJoin = 'round';
    ctx.strokeStyle = '#100d20';
    ctx.fillStyle = '#f4ecf7';
    const placed = [];
    for (let i = stars.length - 1; i >= 0 && placed.length < 4; i--) {
      const star = stars[i];
      if (!star.name || star.up <= 0) continue;
      const { screenX: x, screenY: y } = star;
      const width = ctx.measureText(star.name).width;
      const gap = star.mag <= 1.35 ? 19 : 13;
      const offsets = [[gap, -15], [-gap - width, -15], [gap, 15], [-gap - width, 15]];
      for (const [dx, dy] of offsets) {
        const left = x + dx;
        const right = left + width;
        const top = y + dy - 14;
        const bottom = top + 28;
        const farX = Math.max(Math.abs(left - CENTER), Math.abs(right - CENTER));
        const farY = Math.max(Math.abs(top - CENTER), Math.abs(bottom - CENTER));
        if (farX * farX + farY * farY > (HORIZON - 8) ** 2) continue;
        if (placed.some(box => left < box.right + 9 && right + 9 > box.left &&
          top < box.bottom + 5 && bottom + 5 > box.top)) continue;
        placed.push({ left, right, top, bottom, name: star.name });
        ctx.strokeText(star.name, left, y + dy);
        ctx.fillText(star.name, left, y + dy);
        break;
      }
    }
    return placed;
  }

  function draw(location, localMs) {
    const orient = skyRotation(location, localMs - location.utcOffset * 3_600_000);
    orient(galacticPole);
    for (const star of stars) orient(star);

    ctx.setTransform(canvas.width / SIZE, 0, 0, canvas.height / SIZE, 0, 0);
    ctx.clearRect(0, 0, SIZE, SIZE);
    drawBezel();
    ctx.save();
    circle(HORIZON);
    ctx.clip();
    drawAtmosphere ??= buildAtmosphere();
    drawAtmosphere();
    drawGrid();
    drawFigures();
    const count = drawStars();
    const labels = drawLabels();
    ctx.restore();
    circle(HORIZON);
    ctx.lineWidth = 1.5;
    ctx.strokeStyle = '#9e83af';
    ctx.stroke();
    return { count, labels };
  }

  function update() {
    const location = locations[city.value];
    // Treat the slider as civil minutes, not elapsed UTC minutes in the browser's zone.
    const localMs = NIGHT + hour.valueAsNumber * 60_000;
    const localTime = clockFormat.format(localMs);
    const localDate = dateFormat.format(localMs);
    clock.value = localTime;
    statusTime.textContent = localTime;
    date.textContent = localDate;
    hour.setAttribute('aria-valuetext', `${localTime}, ${localDate}`);

    const { count, labels } = draw(location, localMs);
    visibleStars.textContent = count;
    const examples = labels.slice(0, 2).map(label => label.name).join(' and ');
    canvas.setAttribute('aria-label', `Night Atlas star map for ${location.name}, ${localDate} at ${localTime}. ${count} charted stars above the horizon${examples ? `, including ${examples}` : ''}.`);
  }

  city.addEventListener('change', update);
  hour.addEventListener('input', update);
  // WebKit can drop the backing surface of a hidden canvas. Paint on reveal,
  // not on page load while the phone still shows the conversation.
  new ResizeObserver(([entry]) => {
    if (entry.contentRect.width) update();
  }).observe(canvas);
  document.fonts.ready.then(() => {
    if (canvas.clientWidth) update();
  });
})();
