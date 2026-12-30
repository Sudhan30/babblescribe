// The landing page's 3D stage. The page is complete without it: every chapter has its own text and a still picture.
// One scroll number, T, drives everything:
//   0 hero, 1..2 voice into words, 3 floating mic, 4 voice keyboard, 5 polishing, 6 meetings,
//   7..8 where your words go (the phone opens into layers), 9 the wave at rest (still picture only).
// Rebuild: see site/stage/README.md. No network use, no storage, no eval, no workers.
import {
  ACESFilmicToneMapping, AdditiveBlending, BoxGeometry, CanvasTexture, CapsuleGeometry, CatmullRomCurve3, CircleGeometry,
  Color, CylinderGeometry, DirectionalLight, DynamicDrawUsage, Euler, ExtrudeGeometry, Group, InstancedBufferAttribute,
  InstancedMesh, Mesh, MeshBasicMaterial, MeshPhysicalMaterial, MeshStandardMaterial, NeutralToneMapping, Object3D,
  PerspectiveCamera, PlaneGeometry, PMREMGenerator, Quaternion, Scene, Shape, ShapeGeometry, SphereGeometry,
  SRGBColorSpace, Texture, TorusGeometry, TubeGeometry, Vector3, WebGLRenderer,
} from 'three';
import { RoomEnvironment } from 'three/examples/jsm/environments/RoomEnvironment.js';

const root = document.documentElement;
const stage = document.querySelector('.stage');
const story = document.querySelector('.story');
const still = 'still' in root.dataset; // set only by site/stage/render_stills.py
const reduced = window.matchMedia('(prefers-reduced-motion: reduce)');

const TAU = Math.PI * 2;
const PHONE_W = 2;
const PHONE_H = 4.2;
const SCREEN_W = 1.88;
const SCREEN_H = SCREEN_W * (1170 / 540);
const FRONT = 0.111;
// The words on the note screenshot, as [left, width, middle] in its 540 by 1170 pixels.
const WORDS = [
  [66, 83, 156], [156, 29, 156], [191, 48, 156], [246, 42, 156], [296, 82, 156], [385, 29, 156], [420, 36, 156],
  [66, 52, 192], [125, 50, 192], [182, 74, 192], [263, 36, 192], [305, 94, 192], [406, 65, 192],
  [66, 36, 228], [109, 43, 228],
];

const clamp = (v, a = 0, b = 1) => Math.min(b, Math.max(a, v));
const smooth = (v) => { const t = clamp(v); return t * t * (3 - 2 * t); };
const mix = (a, b, t) => a + (b - a) * t;
const noise = (i, k) => { const v = Math.sin(i * 12.9898 + k * 78.233) * 43758.5453; return v - Math.floor(v); };

function roundedShape(w, h, r) {
  const x = -w / 2;
  const y = -h / 2;
  const s = new Shape();
  s.moveTo(x + r, y);
  s.lineTo(x + w - r, y);
  s.absarc(x + w - r, y + r, r, -Math.PI / 2, 0, false);
  s.lineTo(x + w, y + h - r);
  s.absarc(x + w - r, y + h - r, r, 0, Math.PI / 2, false);
  s.lineTo(x + r, y + h);
  s.absarc(x + r, y + h - r, r, Math.PI / 2, Math.PI, false);
  s.lineTo(x, y + r);
  s.absarc(x + r, y + r, r, Math.PI, Math.PI * 1.5, false);
  return s;
}

/** A flat rounded rectangle whose picture coordinates run 0..1 across it. */
function face(w, h, r) {
  const g = new ShapeGeometry(roundedShape(w, h, r), 24);
  const p = g.attributes.position;
  const uv = g.attributes.uv;
  for (let i = 0; i < p.count; i++) uv.setXY(i, p.getX(i) / w + 0.5, p.getY(i) / h + 0.5);
  return g;
}

function slab(w, h, r, depth, bevel, material) {
  const g = new ExtrudeGeometry(roundedShape(w - bevel * 2, h - bevel * 2, Math.max(r - bevel, 0.01)), {
    depth: depth - bevel * 2, bevelThickness: bevel, bevelSize: bevel, bevelSegments: 4, curveSegments: 24,
  });
  g.translate(0, 0, -(depth - bevel * 2) / 2);
  return new Mesh(g, material);
}

const standard = (color, roughness = 0.45, metalness = 0) => new MeshStandardMaterial({ color, roughness, metalness });
const glossy = (color, roughness = 0.25) => new MeshPhysicalMaterial({ color, roughness, clearcoat: 1, clearcoatRoughness: 0.12 });

function canvasTexture(w, h, draw) {
  const c = document.createElement('canvas');
  c.width = w;
  c.height = h;
  draw(c.getContext('2d'), w, h);
  const t = new CanvasTexture(c);
  t.colorSpace = SRGBColorSpace;
  return t;
}

function loadTexture(url, anisotropy) {
  return new Promise((resolve, reject) => {
    const image = new Image();
    image.onload = () => {
      const t = new Texture(image);
      t.colorSpace = SRGBColorSpace;
      t.anisotropy = anisotropy;
      t.needsUpdate = true;
      resolve(t);
    };
    image.onerror = reject;
    image.src = url;
  });
}

function padlock(material) {
  const g = new Group();
  const body = slab(0.62, 0.5, 0.12, 0.2, 0.04, material);
  body.position.y = -0.16;
  const loop = new Mesh(new TorusGeometry(0.2, 0.052, 16, 32, Math.PI), material);
  loop.position.y = 0.17;
  const legs = [-0.2, 0.2].map((x) => {
    const leg = new Mesh(new CylinderGeometry(0.052, 0.052, 0.12, 16), material);
    leg.position.set(x, 0.12, 0);
    return leg;
  });
  const hole = new Mesh(new CircleGeometry(0.065, 24), new MeshBasicMaterial({ color: 0x0e1a16 }));
  hole.position.set(0, -0.14, 0.101);
  g.add(body, loop, ...legs, hole);
  return g;
}

function buildPhone(textures) {
  const phone = new Group();
  const front = new Group(); // glass and screen: the first layer to lift away
  const back = new Group();

  const metal = standard(0xaeb8b4, 0.26, 1);
  const shell = slab(PHONE_W, PHONE_H, 0.28, 0.2, 0.035, metal);
  const backGlass = new Mesh(face(PHONE_W - 0.08, PHONE_H - 0.08, 0.25), glossy(0x14463d, 0.34));
  backGlass.rotation.y = Math.PI;
  backGlass.position.z = -0.102;
  const lens = new Group();
  const bump = slab(0.62, 0.62, 0.18, 0.08, 0.02, standard(0x1d5a4f, 0.3, 0.6));
  const glass = new Mesh(new CylinderGeometry(0.17, 0.17, 0.05, 32), glossy(0x050a09, 0.05));
  glass.rotation.x = Math.PI / 2;
  glass.position.z = -0.05;
  lens.add(bump, glass);
  lens.position.set(0.5, 1.55, -0.13);
  const keys = [[0.95, 0.62], [0.2, 0.36]].map(([y, h]) => {
    const key = new Mesh(new BoxGeometry(0.035, h, 0.075), metal);
    key.position.set(PHONE_W / 2 + 0.008, y, 0);
    return key;
  });
  back.add(shell, backGlass, lens, ...keys);

  const bezel = new Mesh(face(PHONE_W - 0.07, PHONE_H - 0.07, 0.25), glossy(0x040706, 0.1));
  bezel.position.z = FRONT - 0.008;
  const screenGeometry = face(SCREEN_W, SCREEN_H, 0.19);
  const screen = new Mesh(screenGeometry, new MeshBasicMaterial({ map: textures.home, toneMapped: false }));
  screen.position.z = FRONT;
  const over = new Mesh(screenGeometry, new MeshBasicMaterial({ map: textures.words, toneMapped: false, transparent: true, opacity: 0, depthWrite: false }));
  over.position.z = FRONT + 0.001;
  // Only the reflection of the room shows on this black pane, added on top of the picture.
  const sheen = new Mesh(screenGeometry, new MeshStandardMaterial({ color: 0x000000, roughness: 0.16, envMapIntensity: 0.3, opacity: 0.45, transparent: true, blending: AdditiveBlending, depthWrite: false }));
  sheen.position.z = FRONT + 0.002;
  const pinhole = new Mesh(new CircleGeometry(0.036, 24), new MeshBasicMaterial({ color: 0x050807 }));
  pinhole.position.set(0, SCREEN_H / 2 - 0.12, FRONT + 0.003);
  front.add(bezel, screen, over, sheen, pinhole);

  // The layers inside.
  const model = new Group();
  model.add(slab(1.86, 4.04, 0.2, 0.08, 0.02, glossy(0x0f4a41, 0.3)));
  const chipBars = new Group();
  const bar = new CapsuleGeometry(0.045, 1, 6, 12);
  const barMaterials = [glossy(0x92d5c4), glossy(0xd1baec), glossy(0xf1b899)];
  for (let i = 0; i < 9; i++) {
    for (let j = 0; j < 3; j++) {
      const b = new Mesh(bar, barMaterials[(i + j) % 5 === 0 ? 1 : (i * 2 + j) % 7 === 0 ? 2 : 0]);
      const height = 0.12 + 0.34 * noise(i, j + 3);
      b.scale.set(1, height, 1);
      b.position.set((i - 4) * 0.17, (1 - j) * 0.82, 0.09);
      chipBars.add(b);
    }
  }
  model.add(chipBars);

  const notes = new Group();
  notes.add(slab(1.86, 4.04, 0.2, 0.08, 0.02, standard(0xf3f1e9, 0.55)));
  const cardTexture = canvasTexture(256, 112, (c, w, h) => {
    c.fillStyle = '#dcefe8';
    c.fillRect(0, 0, w, h);
    c.fillStyle = '#156b60';
    c.fillRect(20, 22, 120, 14);
    c.fillStyle = '#6d867d';
    c.fillRect(20, 54, 210, 9);
    c.fillRect(20, 76, 170, 9);
  });
  [1.35, 0.55, -0.25].forEach((y) => {
    const card = new Mesh(face(1.52, 0.66, 0.1), new MeshStandardMaterial({ map: cardTexture, roughness: 0.6 }));
    card.position.set(0, y, 0.046);
    notes.add(card);
  });
  const notesLock = padlock(glossy(0x156b60));
  notesLock.position.set(0, -1.2, 0.15);
  notes.add(notesLock);

  const keyLayer = new Group();
  keyLayer.add(slab(1.86, 4.04, 0.2, 0.08, 0.02, glossy(0x243832, 0.35)));
  const gold = standard(0xf1b899, 0.24, 0.85);
  const key = new Group();
  const bow = new Mesh(new TorusGeometry(0.34, 0.095, 20, 48), gold);
  bow.position.y = 0.55;
  const shaft = slab(0.17, 1.2, 0.07, 0.15, 0.03, gold);
  shaft.position.y = -0.34;
  const teeth = [[0.18, -0.62], [0.14, -0.86]].map(([w, y]) => {
    const t = slab(w + 0.08, 0.13, 0.04, 0.13, 0.025, gold);
    t.position.set(w / 2 + 0.06, y, 0);
    return t;
  });
  key.add(bow, shaft, ...teeth);
  key.position.z = 0.13;
  keyLayer.add(key);

  phone.add(front, model, notes, keyLayer, back);
  return { phone, front, back, model, notes, keyLayer, screen, over, sheen };
}

function buildDestinations() {
  const server = new Group();
  const caseMaterial = glossy(0x2f8f7f, 0.3);
  const lamp = new MeshBasicMaterial({ color: 0xf1b899 });
  [0.34, 0, -0.34].forEach((y) => {
    const unit = slab(1.05, 0.28, 0.07, 0.7, 0.035, caseMaterial);
    unit.position.y = y;
    server.add(unit);
    [-0.34, -0.22].forEach((x) => {
      const dot = new Mesh(new SphereGeometry(0.032, 12, 8), lamp);
      dot.position.set(x, y, 0.36);
      server.add(dot);
    });
  });

  const cloud = new Group();
  const puff = glossy(0xc4abe6, 0.4);
  [[-0.42, -0.08, 0.3], [-0.08, 0.14, 0.43], [0.34, 0.03, 0.34], [0.6, -0.13, 0.22], [0.08, -0.16, 0.34]].forEach(([x, y, r]) => {
    const s = new Mesh(new SphereGeometry(r, 32, 24), puff);
    s.position.set(x, y, 0);
    cloud.add(s);
  });
  return { server, cloud, materials: [[caseMaterial, caseMaterial.color.clone()], [puff, puff.color.clone()], [lamp, lamp.color.clone()]] };
}

/** Capsules drawn in one call. Each keeps round ends at any length: the shader moves the two caps apart. */
function buildWave(count) {
  const geometry = new CapsuleGeometry(1, 0.002, 8, 20);
  const half = new InstancedBufferAttribute(new Float32Array(count), 1);
  half.setUsage(DynamicDrawUsage);
  geometry.setAttribute('aHalf', half);
  const material = new MeshPhysicalMaterial({ roughness: 0.28, clearcoat: 1, clearcoatRoughness: 0.18 });
  material.onBeforeCompile = (shader) => {
    shader.vertexShader = `attribute float aHalf;\n${shader.vertexShader}`.replace(
      '#include <begin_vertex>', '#include <begin_vertex>\ntransformed.y += sign(position.y) * aHalf;');
  };
  const mesh = new InstancedMesh(geometry, material, count);
  mesh.instanceMatrix.setUsage(DynamicDrawUsage);
  mesh.frustumCulled = false;
  return { mesh, half };
}

const curve = (points) => new CatmullRomCurve3(points.map((p) => new Vector3(...p)));
const RIBBON = curve([[3.6, 1.7, -2.4], [1.5, 2.55, -1.9], [-1.5, 1.85, -1.1], [-2.15, 0.1, 0.1], [-1.55, -1.55, 1.1], [-0.35, -1.95, 1.25], [0.25, -1.35, 0.16]]);
const STREAM = curve([[-1.7, -1.9, 0.9], [-1.85, 0.6, 1.3], [-0.7, 2.25, 1.2], [1.5, 1.7, 1], [1.5, 0.1, 0.9], [0.2, 0.35, 0.16]]);

const UP = new Vector3(0, 1, 0);
const tmpA = new Vector3();
const tmpB = new Vector3();

/** Stand a capsule across a path, so the path reads as a sound wave and not as a row of beads. */
function onPath(out, path, u, i, time, amount) {
  path.getPointAt(u, out.p);
  path.getTangentAt(u, tmpA);
  tmpB.copy(UP).addScaledVector(tmpA, -UP.dot(tmpA)).normalize();
  out.q.setFromUnitVectors(UP, tmpB);
  const voice = Math.abs(Math.sin(i * 0.83 + time * 1.7) * Math.sin(i * 0.37 - time * 0.9));
  const fade = smooth(u / 0.1) * (1 - smooth((u - 0.86) / 0.14));
  out.r = 0.062 * fade;
  out.h = (0.03 + amount * voice) * fade;
}

const flat = new Quaternion().setFromEuler(new Euler(0, 0, Math.PI / 2));
const tilt = new Euler();

// Each formation says where capsule i of n is at a moment in time.
const FORMATIONS = {
  ribbon(out, i, n, time) { onPath(out, RIBBON, (i / n + time * 0.016) % 1, i, time, 0.36); },
  stream(out, i, n, time) { onPath(out, STREAM, (i / n + time * 0.05) % 1, i, time, 0.26); },
  words(out, i) {
    const word = WORDS[i];
    if (!word) return FORMATIONS.sunk(out, i);
    const [x, w, y] = word;
    const unit = SCREEN_W / 540;
    out.p.set((x + w / 2 - 270) * unit, (585 - y) * unit, FRONT + 0.075);
    out.q.copy(flat);
    out.r = 0.043;
    out.h = Math.max((w * unit) / 2 - 0.043, 0.01);
  },
  sunk(out, i) {
    const word = WORDS[i % WORDS.length];
    const unit = SCREEN_W / 540;
    out.p.set((word[0] + word[1] / 2 - 270) * unit, (585 - word[2]) * unit, FRONT - 0.05);
    out.q.copy(flat);
    out.r = 0;
    out.h = 0;
  },
  ring(out, i, n, time) {
    const a = (i / n) * TAU + time * 0.12;
    out.p.set(Math.cos(a) * 1.75, -Math.sin(a) * 2.45 * 0.92 + 0.05, Math.sin(a) * 1.3);
    out.q.setFromEuler(tilt.set(0, 0, Math.cos(a) * 0.18));
    out.r = 0.052;
    out.h = 0.03 + 0.2 * Math.abs(Math.sin(i * 0.9 + time * 2) * Math.sin(i * 0.31));
  },
  river(out, i, n, time) {
    const side = i % 2 ? 1 : -1;
    const u = (Math.floor(i / 2) / Math.ceil(n / 2) + time * 0.06) % 1;
    const away = 1 - u;
    out.p.set(side * (0.22 + 2.35 * away), -1.62 - 0.75 * Math.sin(away * Math.PI) + 0.15 * away, 0.4 + Math.sin(u * Math.PI) * 0.25);
    out.q.identity();
    out.r = 0.05 * smooth(u * 8) * smooth(away * 6);
    out.h = (0.02 + 0.3 * Math.abs(Math.sin(i * 1.3 + time * 2.6))) * smooth(away * 1.6) * smooth(u * 8);
  },
  polish(out, i, n, time) {
    const u = i / (n - 1);
    const rough = 1 - smooth((u - 0.3) / 0.45);
    const x = (u - 0.5) * 4.1;
    out.p.set(x, -0.25 + Math.sin(x * 1.5 + time * 0.6) * 0.22 + (noise(i, 1) - 0.5) * 1.3 * rough, -0.75 + (noise(i, 2) - 0.5) * rough);
    out.q.setFromEuler(tilt.set((noise(i, 3) - 0.5) * 1.4 * rough, 0, (noise(i, 4) - 0.5) * 2.2 * rough));
    out.r = 0.05;
    out.h = mix(0.16 + 0.2 * Math.abs(Math.sin(i * 0.45 + time)), 0.04 + 0.4 * noise(i, 5), rough);
  },
  meeting(out, i, n, time) {
    const speaker = i % 3;
    const k = Math.floor(i / 3) / Math.ceil(n / 3);
    const side = speaker === 1 ? 1 : -1;
    const x = side * (0.55 + k * 1.7);
    out.p.set(x, [1.35, 0.05, -1.3][speaker] + Math.sin(k * 5 + speaker) * 0.12, -0.55 + Math.sin(k * Math.PI) * 0.6);
    out.q.identity();
    out.r = 0.048;
    const talking = 0.45 + 0.55 * smooth(Math.sin(time * 1.1 - speaker * TAU / 3) * 2);
    out.h = (0.03 + 0.36 * noise(i, 6) * talking) * smooth((1 - k) * 4);
  },
  rest(out, i, n) {
    const u = i / (n - 1);
    const x = (u - 0.5) * 7;
    const swell = Math.exp(-((x * x) / 5));
    out.p.set(x, Math.sin(x * 1.25) * 0.34, Math.cos(x * 2.1) * 0.55);
    out.q.setFromEuler(tilt.set(Math.sin(i) * 0.12, 0, -Math.cos(x * 1.25) * 0.34));
    out.r = 0.07;
    out.h = 0.03 + swell * (0.16 + 0.42 * noise(i, 7));
  },
};
const KEYS = [[0, 'ribbon'], [1, 'stream'], [1.66, 'words'], [1.82, 'words'], [2.1, 'sunk'], [3, 'ring'], [4, 'river'], [5, 'polish'], [6, 'meeting'], [7, 'sunk'], [8.4, 'sunk'], [9, 'rest']];

const paint = { teal: new Color(0x1f8a76), mint: new Color(0x86cdbb), lav: new Color(0xb29ade), peach: new Color(0xf0ab86) };
const baseColor = (i) => (i % 9 === 4 ? paint.lav : i % 11 === 7 ? paint.peach : i % 3 === 1 ? paint.mint : paint.teal);
const speakerColor = [paint.teal, paint.lav, paint.peach];

function createStage(renderer, textures, small) {
  const scene = new Scene();
  const camera = new PerspectiveCamera(28, 1, 0.1, 60);
  camera.position.z = 14;
  // The room the metal and glass mirror. It is drawn on the GPU, so it has to be drawn again after a lost context.
  const relight = () => {
    scene.environment?.dispose();
    scene.environment = new PMREMGenerator(renderer).fromScene(new RoomEnvironment(), 0.04).texture;
  };
  relight();
  scene.environmentIntensity = 0.72;
  const keyLight = new DirectionalLight(0xfff6ec, 1.5);
  keyLight.position.set(-4, 5, 6);
  const rim = new DirectionalLight(0x9fe8d6, 1.6);
  rim.position.set(5, 1.5, -3);
  scene.add(keyLight, rim);

  const rig = new Group();
  scene.add(rig);
  const parts = buildPhone(textures);
  rig.add(parts.phone);

  const count = small ? 30 : 44;
  const wave = buildWave(count);
  rig.add(wave.mesh);

  const shadowTexture = canvasTexture(256, 256, (c) => {
    const g = c.createRadialGradient(128, 128, 0, 128, 128, 128);
    g.addColorStop(0, 'rgba(6,30,25,.5)');
    g.addColorStop(0.55, 'rgba(6,30,25,.18)');
    g.addColorStop(1, 'rgba(6,30,25,0)');
    c.fillStyle = g;
    c.fillRect(0, 0, 256, 256);
  });
  const shadow = new Mesh(new PlaneGeometry(3.4, 1.5), new MeshBasicMaterial({ map: shadowTexture, transparent: true, depthWrite: false, toneMapped: false }));
  shadow.rotation.x = -1.3;
  shadow.position.set(0.15, -PHONE_H / 2 - 0.22, 0);
  rig.add(shadow);

  const dest = buildDestinations();
  rig.add(dest.server, dest.cloud);

  const openPose = new Euler(0.15, -0.9, 0.02);
  const onLayer = (x, y, z) => new Vector3(x, y, z).applyEuler(openPose).toArray();
  const layouts = {
    wide: {
      server: [3, 1.55], cloud: [2.95, -1.6],
      routes: [
        curve([onLayer(0.6, 1.8, 0.7), [0.7, 2.6, 0.5], [2, 2.35, 0.2], [2.55, 1.6, 0]]),
        curve([onLayer(0.6, -1.8, 0.7), [0.7, -2.6, 0.5], [1.8, -2.3, 0.2], [2.4, -1.7, 0]]),
      ],
    },
    tall: {
      server: [0.7, 3.45], cloud: [-0.5, -3.45],
      routes: [
        curve([onLayer(0.4, 1.9, 0.7), [-0.9, 2.95, 0.5], [-0.35, 3.45, 0.2], [0.1, 3.45, 0]]),
        curve([onLayer(0.4, -1.9, 0.7), [0.9, -2.95, 0.5], [0.6, -3.45, 0.2], [0.2, -3.45, 0]]),
      ],
    },
  };
  let layout = layouts.wide;
  const routeMaterial = new MeshBasicMaterial({ color: 0x92d5c4 });
  const cloudMaterial = new MeshBasicMaterial({ color: 0xd1baec });
  for (const each of Object.values(layouts)) {
    each.tubes = each.routes.map((r, i) => {
      const tube = new Mesh(new TubeGeometry(r, 80, 0.026, 8), i ? cloudMaterial : routeMaterial);
      tube.visible = false;
      rig.add(tube);
      return tube;
    });
  }

  const bigLock = padlock(glossy(0x92d5c4));
  bigLock.position.set(0, -0.2, 0.55);
  rig.add(bigLock);

  // Points the HTML labels follow.
  const anchor = (parent, x, y, z = 0) => { const o = new Object3D(); o.position.set(x, y, z); parent.add(o); return o; };
  const anchors = {
    screen: anchor(parts.front, 0, 2.3),
    model: anchor(parts.model, 0, -2.3),
    notes: anchor(parts.notes, 0, 2.3),
    key: anchor(parts.keyLayer, 0, -2.3),
    server: anchor(dest.server, 0, 0.8),
    cloud: anchor(dest.cloud, 0, -0.75),
  };

  const a = { p: new Vector3(), q: new Quaternion(), r: 0, h: 0 };
  const b = { p: new Vector3(), q: new Quaternion(), r: 0, h: 0 };
  const dummy = new Object3D();
  const color = new Color();
  const grey = new Color(0x55655f);

  function placeWave(T, time, open) {
    let k = 0;
    while (k < KEYS.length - 2 && T >= KEYS[k + 1][0]) k++;
    const [t0, from] = KEYS[k];
    const [t1, to] = KEYS[k + 1];
    const f = clamp((T - t0) / (t1 - t0));
    const speaking = from === 'meeting' ? 1 - smooth(f * 1.6) : to === 'meeting' ? smooth(f * 1.6 - 0.6) : 0;
    const packets = smooth((T - 7.3) / 0.4) * open;
    for (let i = 0; i < count; i++) {
      // Capsules leave one after another, so a change of shape travels along the wave.
      const late = (i / count) * 0.24;
      const g = smooth((f - 0.08 - late) / 0.62);
      FORMATIONS[from](a, i, count, time);
      FORMATIONS[to](b, i, count, time);
      a.p.lerp(b.p, g);
      a.p.z += Math.sin(g * Math.PI) * (noise(i, 8) - 0.35) * (to === 'words' ? 0.9 : 0.5);
      a.q.slerp(b.q, g);
      let r = mix(a.r, b.r, g);
      let h = mix(a.h, b.h, g);
      if (T > 7 && T < 8.5 && i < 10) {
        const route = layout.routes[i % 2];
        const u = (time * 0.13 + i / 10) % 1;
        route.getPointAt(u, a.p);
        route.getTangentAt(u, tmpA);
        a.q.setFromUnitVectors(UP, tmpA);
        r = 0.052 * packets * smooth(u * 6) * smooth((1 - u) * 6);
        h = 0.07;
      }
      dummy.position.copy(a.p);
      dummy.quaternion.copy(a.q);
      dummy.scale.setScalar(Math.max(r, 0.00001));
      dummy.updateMatrix();
      wave.mesh.setMatrixAt(i, dummy.matrix);
      wave.half.array[i] = r > 0.0005 ? h / r : 0;
      color.copy(baseColor(i));
      if (speaking) color.lerp(speakerColor[i % 3], speaking);
      wave.mesh.setColorAt(i, color);
    }
    wave.mesh.instanceMatrix.needsUpdate = true;
    wave.mesh.instanceColor.needsUpdate = true;
    wave.half.needsUpdate = true;
  }

  const screenAt = (T) => (T < 1.45 ? 'home' : T < 1.99 ? 'empty' : T < 2.5 ? 'words' : T < 3.5 ? 'floating'
    : T < 4.5 ? 'keyboard' : T < 5.5 ? 'note' : T < 6.5 ? 'meeting' : 'home');
  const YAW = [[0, -0.4], [1, -0.16], [1.5, 0], [2, 0], [3, 0.3], [4, -0.3], [5, 0.26], [6, -0.26], [7, -0.3], [9, -0.3]];
  const yawAt = (T) => {
    let k = 0;
    while (k < YAW.length - 2 && T >= YAW[k + 1][0]) k++;
    return mix(YAW[k][1], YAW[k + 1][1], smooth((T - YAW[k][0]) / (YAW[k + 1][0] - YAW[k][0])));
  };

  /** Draw one frame. view = {T, time, lock, rect, width, height, lean} with rect in canvas pixels. */
  function draw(view) {
    const { T, time, lock, rect, width, height, lean } = view;
    const open = smooth((T - 7.02) / 0.55) * (1 - lock) * (1 - smooth((T - 8.4) / 0.4));
    const resting = smooth(T - 8);
    const there = smooth((T - 6.75) / 0.35) * (1 - resting);

    // The one camera move: the whole scene is fitted into the free space of the current chapter.
    const unit = height / (2 * camera.position.z * Math.tan((camera.fov * Math.PI) / 360));
    const upright = rect.h > rect.w * 1.15 && there > 0.01;
    for (const tube of layout.tubes) tube.visible = false;
    layout = upright ? layouts.tall : layouts.wide;
    dest.server.position.set(layout.server[0], layout.server[1], 0);
    dest.cloud.position.set(layout.cloud[0], layout.cloud[1], 0);
    const wide = mix(mix(2.75, upright ? 4.7 : 6.7, there), 7.6, resting);
    const tall = mix(mix(4.75, upright ? 8.8 : 5.6, there), 3.2, resting);
    const scale = Math.min(rect.w / (wide * unit), rect.h / (tall * unit));
    rig.scale.setScalar(scale);
    rig.position.set((rect.x + rect.w / 2 - width / 2) / unit - (upright ? 0 : 0.8) * there * scale, -(rect.y + rect.h / 2 - height / 2) / unit, 0);
    rig.rotation.set(resting * 0.34, -resting * 0.22, 0);

    let spin = 0;
    for (let k = 2; k <= 6; k++) spin += TAU * smooth((T - k - 0.18) / 0.64);
    parts.phone.visible = resting < 0.5;
    shadow.visible = resting < 0.5;
    parts.phone.rotation.set(
      mix(0.05 * (1 - smooth(T)), openPose.x, open) + lean.y,
      mix(yawAt(T) + spin, openPose.y, open) + lean.x,
      mix(0.05 * (1 - smooth(T)), openPose.z, open),
    );
    parts.phone.position.y = Math.sin(time * 0.7) * 0.035 * (1 - smooth(T - 1));
    shadow.material.opacity = 1 - open * 0.8;

    parts.front.position.z = open * 2.1;
    parts.model.position.z = open * 0.7;
    parts.notes.position.z = open * -0.68;
    parts.keyLayer.position.z = open * -2.05;
    parts.back.position.z = open * -2.5;
    parts.back.visible = open < 0.35;
    const inside = open > 0.02;
    parts.model.visible = inside;
    parts.notes.visible = inside;
    parts.keyLayer.visible = inside;

    // Seen head on, the pane would mirror the light behind the camera and wash the words out, so it shines only when turned.
    parts.sheen.material.opacity = 0.45 * clamp(Math.abs(Math.sin(parts.phone.rotation.y)) * 3.5);
    const name = screenAt(T);
    if (parts.screen.material.map !== textures[name]) parts.screen.material.map = textures[name];
    parts.over.material.opacity = T < 2.5 ? smooth((T - 1.86) / 0.12) : 0;
    parts.over.visible = parts.over.material.opacity > 0;

    dest.server.visible = dest.cloud.visible = there > 0.01;
    dest.server.scale.setScalar(there * mix(0.78, 1, open));
    dest.cloud.scale.setScalar(there * mix(0.78, 1, open));
    for (const [material, original] of dest.materials) material.color.copy(original).lerp(grey, lock);
    layout.tubes.forEach((tube) => {
      const total = tube.geometry.index.count;
      const reach = smooth((open - 0.35) / 0.65);
      tube.visible = reach > 0.001;
      tube.geometry.setDrawRange(0, Math.floor((total * reach) / 48) * 48);
    });
    const shut = smooth((lock - 0.45) / 0.55) * there;
    bigLock.visible = shut > 0.01;
    bigLock.scale.setScalar(shut * 1.15);

    placeWave(T, time, open);
    renderer.render(scene, camera);
    return { open, there, anchors };
  }

  function resize(width, height, ratio) {
    renderer.setPixelRatio(ratio);
    renderer.setSize(width, height, false);
    camera.aspect = width / height;
    camera.updateProjectionMatrix();
  }

  const at = new Vector3();
  const project = (object, width, height) => {
    object.getWorldPosition(at).project(camera);
    return [(at.x / 2 + 0.5) * width, (0.5 - at.y / 2) * height];
  };
  return { draw, resize, project, relight };
}

function webglWorks() {
  try {
    return Boolean(document.createElement('canvas').getContext('webgl2'));
  } catch {
    return false;
  }
}

async function start() {
  const canvas = stage.querySelector('canvas');
  const small = Math.min(window.innerWidth, window.innerHeight) < 600;
  const renderer = new WebGLRenderer({ canvas, alpha: true, antialias: true, powerPreference: 'high-performance', preserveDrawingBuffer: still });
  renderer.toneMapping = NeutralToneMapping || ACESFilmicToneMapping;
  const anisotropy = Math.min(8, renderer.capabilities.getMaxAnisotropy());
  const names = ['home', 'empty', 'words', 'floating', 'keyboard', 'note', 'meeting'];
  const loaded = await Promise.all(names.map((n) => loadTexture(stage.dataset[n], anisotropy)));
  const textures = Object.fromEntries(names.map((n, i) => [n, loaded[i]]));
  const view = createStage(renderer, textures, small);

  if (still) {
    window.__still = (T, lock, width, height, rect) => {
      view.resize(width, height, 1);
      view.draw({ T, time: 7.4, lock, width, height, lean: { x: 0, y: 0 }, rect });
      return canvas.toDataURL('image/webp', 0.84);
    };
    root.classList.add('still-ready');
    return;
  }

  const lockSwitch = document.querySelector('#phone-only');
  const labels = [...stage.querySelectorAll('[data-label]')];
  const chapters = [...document.querySelectorAll('[data-chapter]')];
  const curtain = stage.querySelector('.curtain');
  const where = document.querySelector('[data-chapter="where"]');
  const hero = document.querySelector('[data-chapter="hero"]');

  root.classList.add('live');
  if (window.location.hash) document.getElementById(window.location.hash.slice(1))?.scrollIntoView();

  let width = 0;
  let height = 0;
  let stops = [];
  let rects = [];

  // Measure once per layout: where each chapter leaves room for the scene, and at which scroll position T is what.
  function measure() {
    width = stage.clientWidth;
    height = stage.clientHeight;
    view.resize(width, height, Math.min(window.devicePixelRatio || 1, small ? 1.5 : 2));
    const desktop = width >= 880;
    const top = (el) => el.getBoundingClientRect().top - story.getBoundingClientRect().top;
    stops = [];
    rects = [];
    const add = (scroll, T, rect) => { stops.push([scroll, T]); rects.push([T, rect]); };
    const storyTop = story.getBoundingClientRect().top + window.scrollY;
    for (const chapter of chapters) {
      const kind = chapter.dataset.chapter;
      const c = top(chapter);
      const run = Math.max(chapter.offsetHeight - height, 0);
      const copy = chapter.querySelector('.copy');
      const side = desktop ? { x: width * 0.47, y: 40, w: width * 0.5, h: height - 70 }
        : { x: 8, y: 12, w: width - 16, h: Math.max(height - copy.offsetHeight - 24, height * 0.3) };
      if (kind === 'hero') {
        const below = copy.getBoundingClientRect().bottom - story.getBoundingClientRect().top + 14;
        const seen = window.innerHeight - storyTop;
        const rect = desktop ? { x: width * 0.5, y: 0, w: width * 0.46, h: seen - 24 }
          : { x: width * 0.1, y: below + height * 0.07, w: width * 0.8, h: Math.max(seen - below - height * 0.07, height * 0.45) };
        add(0, 0, rect);
      } else if (kind === 'words') {
        add(c, 1, side);
        add(c + run, 2.08, side);
      } else if (kind === 'where') {
        const rect = desktop ? { x: width * 0.45, y: 30, w: width * 0.53, h: height - 60 } : side;
        add(c, 7, rect);
        add(c + run * 0.6, 7.7, rect);
        add(c + run, 8, rect);
      } else {
        add(c + run / 2, Number(chapter.dataset.t), side);
      }
    }
  }

  const between = (list, x, key, value) => {
    let k = 0;
    while (k < list.length - 2 && x >= list[k + 1][key]) k++;
    const from = list[k];
    const to = list[k + 1];
    return [from[value], to[value], clamp((x - from[key]) / (to[key] - from[key] || 1))];
  };

  let shownT = null;
  let lock = lockSwitch.checked ? 1 : 0;
  const lean = { x: 0, y: 0 };
  const aim = { x: 0, y: 0 };
  let time = 0;
  let last = 0;
  let frame = 0;
  let onScreen = true;
  let lost = false;

  function tick(now) {
    frame = requestAnimationFrame(tick);
    // A frame stamp can be a little older than the clock read when the loop started, so never step backwards.
    const dt = clamp((now - last) / 1000, 0, 0.05);
    last = now;
    time += dt;
    const ease = (rate) => 1 - Math.exp(-dt * rate);
    const scroll = -story.getBoundingClientRect().top;
    const [t0, t1, f] = between(stops, Math.max(scroll, 0), 0, 1);
    const target = mix(t0, t1, f);
    shownT = shownT === null ? target : mix(shownT, target, ease(9));
    lock = mix(lock, lockSwitch.checked ? 1 : 0, ease(4.5));
    lean.x = mix(lean.x, aim.x, ease(4));
    lean.y = mix(lean.y, aim.y, ease(4));

    const [r0, r1, rf] = between(rects, shownT, 0, 1);
    const g = smooth(rf);
    const rect = { x: mix(r0.x, r1.x, g), y: mix(r0.y, r1.y, g), w: mix(r0.w, r1.w, g), h: mix(r0.h, r1.h, g) };
    const drawn = view.draw({ T: shownT, time, lock, rect, width, height, lean });

    // The dark room rises with the section, so its text is always on dark and the text above always on light.
    const edge = where.getBoundingClientRect().top - stage.getBoundingClientRect().top;
    curtain.style.transform = `translateY(${clamp(edge, 0, height)}px)`;
    const show = smooth((drawn.open - 0.6) / 0.4);
    for (const label of labels) {
      const name = label.dataset.label;
      const outside = name === 'server' || name === 'cloud';
      const opacity = outside ? drawn.there : show;
      label.style.opacity = opacity.toFixed(2);
      if (opacity > 0) {
        const [x, y] = view.project(drawn.anchors[name], width, height);
        const half = label.offsetWidth / 2;
        label.style.transform = `translate(${clamp(x, half + 4, width - half - 4) - half}px, ${clamp(y, 4, height - 24) - 12}px)`;
      }
    }
  }

  function run() {
    const should = onScreen && !document.hidden && !lost && !reduced.matches;
    if (should && !frame) {
      last = performance.now();
      frame = requestAnimationFrame(tick);
    } else if (!should && frame) {
      cancelAnimationFrame(frame);
      frame = 0;
    }
  }

  measure();
  const observer = new ResizeObserver(() => measure());
  observer.observe(stage);
  observer.observe(hero);
  document.fonts.ready.then(measure);
  new IntersectionObserver(([entry]) => { onScreen = entry.isIntersecting; run(); }).observe(story);
  document.addEventListener('visibilitychange', run);
  reduced.addEventListener('change', () => { setLive(!reduced.matches && !lost); run(); });
  // Switching between the two layouts changes the page height, so the chapter being read is kept on screen.
  function setLive(on) {
    const reading = window.scrollY > 0 && chapters.find((c) => c.getBoundingClientRect().bottom > window.innerHeight / 2);
    root.classList.toggle('live', on);
    if (reading) reading.scrollIntoView();
  }
  // Without a context the page goes back to being the plain one, with its still pictures, until the context returns.
  canvas.addEventListener('webglcontextlost', (e) => { e.preventDefault(); lost = true; run(); setLive(false); });
  canvas.addEventListener('webglcontextrestored', () => {
    lost = false;
    setLive(true);
    view.relight();
    measure();
    run();
  });
  if (window.matchMedia('(pointer: fine)').matches) {
    window.addEventListener('pointermove', (e) => {
      aim.x = (e.clientX / window.innerWidth - 0.5) * 0.24;
      aim.y = (e.clientY / window.innerHeight - 0.5) * 0.12;
    }, { passive: true });
  }
  run();
  requestAnimationFrame(() => root.classList.add('ready'));
}

// Only after the page has painted, only when motion is welcome, and only where the browser can draw it.
if (stage && story && !reduced.matches && webglWorks()) {
  const begin = () => requestAnimationFrame(() => setTimeout(() => start().catch(() => root.classList.remove('live', 'ready')), 0));
  if (document.readyState === 'complete') begin();
  else window.addEventListener('load', begin, { once: true });
}
