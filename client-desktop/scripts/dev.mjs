import { spawn } from 'node:child_process';
import { createRequire } from 'node:module';
import * as net from 'node:net';
import * as path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '..');
const require = createRequire(import.meta.url);
const electronBin = require('electron');
const tscBin = path.join(rootDir, 'node_modules', 'typescript', 'bin', 'tsc');
const viteBin = path.join(rootDir, 'node_modules', 'vite', 'bin', 'vite.js');
const electronArgs = process.argv.slice(2);

function isPortFree(port, host = '127.0.0.1') {
  return new Promise((resolve) => {
    const server = net.createServer();
    server.once('error', () => resolve(false));
    server.once('listening', () => {
      server.close(() => resolve(true));
    });
    server.listen(port, host);
  });
}

async function pickFreePort(startPort = 5173, attempts = 15) {
  for (let i = 0; i < attempts; i++) {
    const candidate = startPort + i;
    if (await isPortFree(candidate)) {
      return candidate;
    }
  }
  throw new Error(`No free dev port found in range ${startPort}-${startPort + attempts - 1}`);
}

function waitForPort(port, host = '127.0.0.1', timeoutMs = 15000) {
  const started = Date.now();
  return new Promise((resolve, reject) => {
    const tryConnect = () => {
      const socket = net.connect({ port, host });
      socket.once('connect', () => {
        socket.end();
        resolve();
      });
      socket.once('error', () => {
        socket.destroy();
        if (Date.now() - started > timeoutMs) {
          reject(new Error(`Timed out waiting for Vite dev server on ${host}:${port}`));
        } else {
          setTimeout(tryConnect, 150);
        }
      });
    };
    tryConnect();
  });
}

function runAndWait(cmd, args, cwd) {
  return new Promise((resolve, reject) => {
    const child = spawn(cmd, args, {
      cwd,
      stdio: 'inherit'
    });
    child.once('exit', (code) => {
      if (code === 0) {
        resolve();
      } else {
        reject(new Error(`${cmd} ${args.join(' ')} exited with code ${code}`));
      }
    });
  });
}

async function main() {
  console.log('[desktop] compiling electron main/preload...');
  await runAndWait(process.execPath, [tscBin, '-p', 'tsconfig.electron.json'], rootDir);

  const vitePort = await pickFreePort(5173, 15);
  console.log(`[desktop] starting Vite dev server on http://127.0.0.1:${vitePort}...`);
  const viteProc = spawn(process.execPath, [viteBin, '--port', String(vitePort), '--strictPort'], {
    cwd: rootDir,
    stdio: 'inherit'
  });

  const cleanup = () => {
    if (!viteProc.killed) {
      viteProc.kill();
    }
  };
  process.on('SIGINT', cleanup);
  process.on('SIGTERM', cleanup);

  await waitForPort(vitePort);
  console.log('[desktop] launching Electron...');
  const electronProc = spawn(electronBin, ['.', ...electronArgs], {
    cwd: rootDir,
    stdio: 'inherit',
    env: {
      ...process.env,
      VITE_DEV_SERVER_URL: `http://127.0.0.1:${vitePort}`
    }
  });

  electronProc.once('exit', (code) => {
    cleanup();
    process.exit(code ?? 0);
  });
}

main().catch((err) => {
  console.error('[desktop] dev launch failed:', err);
  process.exit(1);
});
