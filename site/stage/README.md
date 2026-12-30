# The landing page's 3D stage

`stage.js` is the readable source. `site/assets/stage.js` is the built file the Worker serves. It bundles
[three.js](https://threejs.org) 0.188.0 (MIT, see `site/assets/stage.LICENSE.txt`).

## Rebuild the script

```sh
cd site/stage
bun install --frozen-lockfile
bun run build
```

Commit `site/assets/stage.js`. Never commit `node_modules`.

## Rebuild the pictures

The screens come from `docs/screenshots/readme/` and from the framed store pictures, which are not in this repository.
Pass their folder as the argument. The same command makes the font subset from the app's own Inter
(SIL Open Font License, `site/assets/fonts/Inter-OFL.txt`).

```sh
python3 -I site/stage/make_assets.py FRAMED_PICTURES_DIR
```

The still pictures are rendered from the 3D scene itself. They are shown with no script, no WebGL or reduced motion, so
render them again after a change to the scene or to a screen:

```sh
python3 -I scripts/build_site.py
node site/stage/serve.mjs site/dist/worker.js 8787   # leave it running in another terminal
python3 -I site/stage/render_stills.py http://127.0.0.1:8787/
python3 -I scripts/build_site.py                     # embed the new pictures
```

## Look at the page

```sh
python3 -I scripts/build_site.py
node site/stage/serve.mjs
```

This serves the Worker on `127.0.0.1:8787` with the same headers as the live site.
