# Website

This website is built with [Docusaurus](https://docusaurus.io/), a static site generator. All commands below are run
from this directory (`site/`), not the repository root.

## Prerequisites

- Node.js `>= 20.19` (see the `engines` field in `package.json`)
- A Node package manager: `npm`, `yarn`, or `pnpm` — examples below use `npm`, substitute your own

## Quick start

Run these commands as a single block to install dependencies and start the local dev server in one go. Most
IDE terminals (including IntelliJ's) let you select multiple lines and execute them together, which avoids
stopping partway through:

```bash
cd site
npm install
npm run start
```

`npm run start` starts a local dev server and opens a browser window at `http://localhost:3000`. Most changes
(content, config, components) are reflected live without restarting the server. If the browser doesn't open
automatically, or the port is already in use, check the terminal output — Docusaurus prints the actual URL and
picks a different port automatically when 3000 is taken.

## Build

```bash
cd site
npm run build
```

Generates static content into the `build/` directory. The output can be served by any static file host — no
Node.js runtime is required to serve it.

To sanity-check a production build locally before deploying:

```bash
npm run serve
```

## Javadoc

The Javadoc is not committed. Every deploy generates it from the source, styled with
`javadoc/resiliencia-javadoc.css` to match the site. `resiliencia-stress` and `resiliencia-examples` are excluded: both
fail `javadoc:aggregate` on a JPMS module-path conflict, and neither is part of the public API. `resiliencia-spring` is
excluded too, because it is not published yet.

To generate it locally:

```bash
# from the repository root
mvn -pl '!resiliencia-stress,!resiliencia-examples,!resiliencia-spring' javadoc:aggregate -Dstylesheetfile="$(pwd)/site/javadoc/resiliencia-javadoc.css"
```

```powershell
# from the repository root (PowerShell)
mvn -pl '!resiliencia-stress,!resiliencia-examples,!resiliencia-spring' javadoc:aggregate "-Dstylesheetfile=$PWD\site\javadoc\resiliencia-javadoc.css"
```

The output is in `target/reports/apidocs/`. Maven does not notice a change in the stylesheet alone, so delete that folder
first to rebuild it. To see it in the local site, copy it to `static/apidocs/`, which git ignores.

## Deployment

Run the "Deploy GitHub Pages" workflow by hand from the Actions tab. It generates the aggregated Javadoc, builds the
site and deploys both to GitHub Pages.

## Troubleshooting

- **Nothing happens / errors when running from an IDE run configuration**: run the commands directly in a terminal
  (integrated or external) instead of through a preconfigured IDE run/npm configuration — those can silently use the
  wrong working directory or a different Node version than the one on your `PATH`.
- **`npm run start` fails immediately**: confirm `node -v` reports `20.19` or higher, and that `npm install` completed
  without errors before starting the server.
- **Stale content after pulling changes**: run `npm run clear` to wipe the Docusaurus cache, then `npm run start`
  again.
