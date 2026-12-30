import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

process.chdir(fileURLToPath(new URL("../", import.meta.url)));
const variants = [
  // ID, English, Chinese, Android directory, Xcode suffix, adaptive layer scale
  ["threshold-classic", "Threshold Classic", "微启门扉·经典", "default", "", .65],
  ["threshold-dramatic", "Threshold Dramatic", "斜隙张力", "alt-dramatic", "-Dramatic", .64],
  ["threshold-glass", "Threshold Glass", "液态霜玻", "alt-glass", "-Glass", .66],
  ["floating-classic", "Floating Threshold Classic", "浮光双翼·经典", "alt-floating-classic", "-FloatingClassic", .68],
  ["floating-luminous", "Floating Threshold Luminous", "浮光双翼·极简霜玻", "alt-floating-luminous", "-FloatingLuminous", .68],
];
const densities = ["mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi"];
const factors = [1, 1.5, 2, 3, 4];
const glyph = "wedged-glyph-mono";
const catalog = {
  app: "Wedged", package: "app.doubao.wedged",
  defaults: { desktop: variants[0][0], mobile: variants[0][0], system: glyph },
  monochromeManifest: "source/monochrome/manifest.json",
  variants: [], monochrome: [],
};
const counts = {};
const temp = mkdtempSync(".build-icons-");
const signature = Buffer.from("89504e470d0a1a0a", "hex");

function run(command, args, input) {
  const result = spawnSync(command, args, { input, maxBuffer: 32 << 20 });
  if (result.error) throw result.error;
  if (result.status !== 0) throw Error(command + " " + args.join(" ") + "\n" + result.stderr);
  return result.stdout;
}

function save(path, data) {
  if (dirname(path) !== ".") mkdirSync(dirname(path), { recursive: true });
  writeFileSync(path, data);
  const bytes = readFileSync(path);
  assert(bytes.length && bytes.equals(data), path);
  const ext = path.split(".").pop();
  counts[ext] = (counts[ext] ?? 0) + 1;
  if (ext === "json") JSON.parse(bytes.toString());
  return path;
}

function json(path, value) {
  return save(path, Buffer.from(JSON.stringify(value, null, 2) + "\n"));
}

function contents(folder, images, properties) {
  return json(folder + "/Contents.json", { images, info: { author: "xcode", version: 1 }, properties });
}

function checkPNG(bytes, size) {
  assert(bytes.length > 45 && bytes.subarray(0, 8).equals(signature));
  assert.equal(bytes.readUInt32BE(16), size);
  assert.equal(bytes.readUInt32BE(20), size);
  assert.equal(bytes.toString("ascii", bytes.length - 8, bytes.length - 4), "IEND");
}

function rasterize(svg, size) {
  const png = run("rsvg-convert", ["-w", String(size), "-h", String(size)], svg);
  checkPNG(png, size);
  return png;
}

function renderer(path, dark = false, scale = 1) {
  let svg = readFileSync(path, "utf8");
  // White inside luminance masks controls visibility and must stay white.
  if (dark) svg = svg.replace(/<mask\b[\s\S]*?<\/mask>|#FFFFFF/gi,
    token => token.startsWith("<") ? token : "#000000");
  if (scale !== 1) {
    const side = 512 / scale;
    const origin = (512 - side) / 2;
    svg = svg.replace('viewBox="0 0 512 512"', `viewBox="${origin} ${origin} ${side} ${side}"`);
  }
  const cache = new Map();
  return size => {
    if (!cache.has(size)) {
      const png = rasterize(svg, size);
      if (path.includes("/mobile/")) assert.equal(png[25], 2, path + " must be opaque RGB");
      if (path.includes("/monochrome/")) assert.equal(png[25], 6, path + " must be RGBA");
      cache.set(size, png);
    }
    return cache.get(size);
  };
}

function windowsRenderer(path, id) {
  // Optical center and full alpha bounds (including glow) in the 512-unit masters.
  const [cx, cy, width, height] = {
    "threshold-classic": [270, 266, 431, 387],
    "floating-classic": [257, 252, 432, 421],
  }[id];
  const source = readFileSync(path, "utf8");
  // Fit the door to both axes, compensating the letter so the seal stays round.
  const ratio = height / width;
  const svg = source.replace(/<g filter="url\(#\w+-letter-shadow\)"/,
    `$& transform="translate(0 ${cy * (1 - ratio)}) scale(1 ${ratio})"`);
  assert.notEqual(svg, source, id + " missing letter group");

  // Supersample so small frames retain the shadow and antialiased corners.
  function master(fill) {
    const w = width / fill, h = height / fill;
    const viewBox = [cx - w / 2, cy - h / 2, w, h].join(" ");
    const cropped = svg.replace('viewBox="0 0 512 512"', `viewBox="${viewBox}" preserveAspectRatio="none"`);
    assert.notEqual(cropped, svg, id + " unexpected viewBox");
    return rasterize(cropped, 1024);
  }
  const small = master(.93), large = master(.89);
  const cache = new Map();
  return size => {
    if (!cache.has(size)) {
      // At 16 px, allow a little more room for fractional edge coverage.
      const input = size === 16 ? master(.90) : size >= 300 ? large : small;
      const png = run("magick", ["-", "-filter", "Box", "-resize", size + "x" + size, "-strip", "png32:-"], input);
      checkPNG(png, size);
      cache.set(size, png);
    }
    return cache.get(size);
  };
}

function ico(path, render, sizes) {
  const frames = sizes.map(render);
  const files = frames.map((png, i) => {
    const file = join(temp, sizes[i] + ".png");
    writeFileSync(file, png);
    return file;
  });
  // ImageMagick may encode smaller entries as DIB. Keep its directory and
  // normalize every payload to the original PNG, updating lengths and offsets.
  const packed = run("magick", [...files, "-strip", "ico:-"]);
  assert.equal(packed.readUInt32LE(), 0x10000);
  assert.equal(packed.readUInt16LE(4), sizes.length);
  const directory = packed.subarray(0, 6 + 16 * sizes.length);
  let offset = directory.length;
  frames.forEach((png, i) => {
    const pos = 6 + 16 * i;
    assert.equal(directory[pos] || 256, sizes[i]);
    directory.writeUInt32LE(png.length, pos + 8);
    directory.writeUInt32LE(offset, pos + 12);
    offset += png.length;
  });
  const bytes = Buffer.concat([directory, ...frames]);
  sizes.forEach((size, i) => {
    const start = bytes.readUInt32LE(18 + i * 16);
    checkPNG(bytes.subarray(start, start + bytes.readUInt32LE(14 + i * 16)), size);
  });
  return save(path, bytes);
}

function chunk(type, data) {
  const header = Buffer.alloc(8);
  header.write(type);
  header.writeUInt32BE(data.length + 8, 4);
  return Buffer.concat([header, data]);
}

function desktop(entry, folder, macRender) {
  const source = entry.sources.windows = "source/desktop/" + entry.id + ".svg";
  const windowsRender = windowsRenderer(source, entry.id);
  const win = "dist/windows/" + folder;
  entry.windows = [ico(win + "/AppIcon.ico", windowsRender, [16, 24, 32, 48, 64, 128, 256])];
  for (const [name, size] of Object.entries({
    "Square44x44Logo.scale-200": 88,
    "Square44x44Logo.targetsize-24_altform-unplated": 24,
    "Square44x44Logo.targetsize-32_altform-unplated": 32,
    "Square44x44Logo.targetsize-48_altform-unplated": 48,
    "Square44x44Logo.targetsize-48_altform-lightunplated": 48,
    "Square150x150Logo.scale-200": 300, StoreLogo: 50, "StoreLogo.scale-200": 100,
    "LockScreenLogo.scale-200": 48, "AppIcon-512": 512,
  })) entry.windows.push(save(win + "/" + name + ".png", windowsRender(size)));

  // macOS 26/27 applies the system Liquid Glass squircle mask; feed the full-bleed opaque master.
  entry.sources.macos = entry.sources.mobile;
  const render = macRender;
  const mac = "dist/macos/" + folder;
  const iconset = mac + "/AppIcon.iconset";
  const appiconset = mac + "/AppIcon.appiconset";
  const images = [];
  for (const pt of [16, 32, 128, 256, 512]) {
    for (const factor of [1, 2]) {
      const size = pt + "x" + pt;
      const filename = "icon_" + size + (factor === 2 ? "@2x" : "") + ".png";
      images.push({ filename, idiom: "mac", size, scale: factor + "x" });
      for (const dir of [iconset, appiconset]) save(dir + "/" + filename, render(pt * factor));
    }
  }
  contents(appiconset, images);
  const types = { icp4: 16, icp5: 32, icp6: 64, ic07: 128, ic08: 256, ic09: 512,
    ic10: 1024, ic11: 32, ic12: 64, ic13: 256, ic14: 512 };
  const chunks = Object.entries(types).map(([type, size]) => chunk(type, render(size)));
  const bytes = chunk("icns", Buffer.concat(chunks));
  assert.equal(bytes.toString("ascii", 0, 4), "icns");
  assert.equal(bytes.readUInt32BE(4), bytes.length);
  entry.macos = { iconset, appiconset, icns: save(mac + "/AppIcon.icns", bytes) };
}

function densitySet(root, type, name, dp, render) {
  return densities.map((density, i) =>
    save(`${root}/${type}-${density}/${name}.png`, render(dp * factors[i])));
}

function mobile(entry, folder, suffix, scale, render = renderer(entry.sources.mobile)) {
  const ios = entry.ios = "dist/ios/AppIcon" + suffix + ".appiconset";
  const base = { idiom: "universal", platform: "ios", size: "1024x1024" };
  save(ios + "/any.png", render(1024));
  save(ios + "/tinted.png", renderer(entry.sources.monochrome)(1024));
  contents(ios, [
    { ...base, filename: "any.png" },
    { ...base, filename: "tinted.png", appearances: [{ appearance: "luminosity", value: "tinted" }] },
  ]);
  const android = "dist/android/" + folder;
  entry.android = {
    launcher: densitySet(android, "mipmap", "ic_launcher", 48, render),
    playStore: save(android + "/ic_launcher-playstore.png", render(512)),
    monochrome: densitySet(android + "/monochrome", "drawable", "ic_launcher_monochrome",
      108, renderer(entry.sources.monochrome, false, scale)),
    scale,
  };
}

function monochrome({ id, file, title, enTitle }) {
  const source = "source/monochrome/" + file;
  const entry = { id, name: { en: enTitle, "zh-CN": title }, source, windows: {} };
  const light = renderer(source);
  const dark = renderer(source, true);
  const win = "dist/windows/monochrome/";
  for (const [theme, render] of Object.entries({ light, dark })) {
    const stem = id + "-" + theme;
    entry.windows[theme] = [
      ico(win + stem + ".ico", render, [16, 24, 32, 48]),
      ...[32, 48, 256].map(size => save(win + size + "/" + stem + ".png", render(size))),
    ];
  }
  const name = id === glyph ? "WedgedMenuBar" : "WedgedMenuBar-" + id;
  const dir = entry.macos = "dist/macos/menubar/" + name + ".imageset";
  const images = [1, 2, 3].map(factor => {
    const scale = factor + "x";
    const filename = name + "Template@" + scale + ".png";
    save(dir + "/" + filename, dark(18 * factor));
    return { filename, idiom: "universal", scale };
  });
  contents(dir, images, { "template-rendering-intent": "template" });
  if (id === glyph) {
    entry.android = densitySet("dist/android/notification", "drawable", "ic_stat_wedged", 24, light);
  }
  catalog.monochrome.push(entry);
}

try {
  for (const [id, en, zh, folder, suffix, scale] of variants) {
    console.log("Building", id);
    const entry = { id, name: { en, "zh-CN": zh }, sources: {
      mobile: "source/mobile/" + id + ".svg",
      monochrome: "source/monochrome/" + id + "-mono.svg",
    } };
    const fullBleed = renderer(entry.sources.mobile);
    if (id.endsWith("-classic")) desktop(entry, folder, fullBleed);
    mobile(entry, folder, suffix, scale, fullBleed);
    catalog.variants.push(entry);
  }
  for (const item of JSON.parse(readFileSync(catalog.monochromeManifest, "utf8"))) monochrome(item);
  json("catalog.json", catalog);
  console.log("Verified", counts);
} finally {
  rmSync(temp, { recursive: true, force: true });
}

