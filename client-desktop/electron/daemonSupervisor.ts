import { spawn, type ChildProcess } from 'node:child_process';
import * as fsSync from 'node:fs';
import * as fs from 'node:fs/promises';
import * as http from 'node:http';
import * as net from 'node:net';
import * as path from 'node:path';
import type { DaemonConnectionProfile } from '../shared/types';
import { DEFAULT_PUBLIC_RELAY, resolveAuthToken } from './config';

export interface DaemonSupervisorOptions {
  isPackaged: boolean;
  resourcesPath: string;
  repoRootDir: string;
  env?: NodeJS.ProcessEnv;
  defaultRelay?: string;
}

export async function resolveManagedRelayArgs(
  dataDir: string,
  env: NodeJS.ProcessEnv = process.env,
  defaultRelay: string = DEFAULT_PUBLIC_RELAY
): Promise<string[]> {
  const envRelay = env.P2PCHAT_RELAY?.trim();
  if (envRelay) {
    const lower = envRelay.toLowerCase();
    if (lower === 'none' || lower === 'direct') {
      return [];
    }
    return envRelay
      .split(',')
      .map((entry) => entry.trim())
      .filter((entry) => entry.length > 0)
      .flatMap((entry) => ['--relay', entry]);
  }

  try {
    const raw = await fs.readFile(path.join(path.resolve(dataDir), 'config.json'), 'utf8');
    const parsed = JSON.parse(raw) as { relays?: unknown };
    if (Array.isArray(parsed.relays) && parsed.relays.length > 0) {
      return [];
    }
  } catch {
    // Missing or unreadable config.json falls through to defaultRelay.
  }

  return defaultRelay.trim().length > 0 ? ['--relay', defaultRelay.trim()] : [];
}

export function probeDaemonHealth(host: string, port: number, timeoutMs = 1200): Promise<boolean> {
  return new Promise((resolve) => {
    let settled = false;
    const finish = (ok: boolean) => {
      if (!settled) {
        settled = true;
        resolve(ok);
      }
    };

    const req = http.get({ host, port, path: '/health', timeout: timeoutMs }, (res) => {
      let body = '';
      res.setEncoding('utf8');
      res.on('data', (chunk: string) => {
        body += chunk;
      });
      res.on('end', () => {
        if (res.statusCode !== 200) {
          finish(false);
          return;
        }
        try {
          const parsed = JSON.parse(body) as { status?: unknown };
          finish(parsed.status === 'ok');
        } catch {
          finish(false);
        }
      });
    });

    req.once('timeout', () => {
      req.destroy();
      finish(false);
    });
    req.once('error', () => {
      finish(false);
    });
  });
}

function isPortAvailable(port: number, host: string): Promise<boolean> {
  return new Promise((resolve) => {
    const server = net.createServer();
    server.once('error', () => resolve(false));
    server.once('listening', () => {
      server.close(() => resolve(true));
    });
    server.listen(port, host);
  });
}

async function pickFreePort(preferred: number, host: string): Promise<number> {
  if (Number.isInteger(preferred) && preferred > 0 && preferred <= 65535) {
    if (await isPortAvailable(preferred, host)) {
      return preferred;
    }
  }
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.once('error', reject);
    server.listen(0, host, () => {
      const addr = server.address();
      server.close(() => {
        if (addr && typeof addr === 'object') {
          resolve(addr.port);
        } else {
          reject(new Error('Could not allocate an ephemeral TCP port'));
        }
      });
    });
  });
}

async function readConfiguredListenPort(dataDir: string): Promise<number> {
  try {
    const raw = await fs.readFile(path.join(path.resolve(dataDir), 'config.json'), 'utf8');
    const parsed = JSON.parse(raw) as { network?: { listenPort?: unknown } };
    const candidate = parsed.network?.listenPort;
    if (typeof candidate === 'number' && Number.isInteger(candidate) && candidate > 0 && candidate <= 65535) {
      return candidate;
    }
  } catch {
    // Ignore missing/unparseable config.json.
  }
  return 9300;
}

function delay(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function runCommand(cmd: string, args: string[], cwd: string): Promise<void> {
  return new Promise((resolve, reject) => {
    const child = spawn(cmd, args, {
      cwd,
      windowsHide: true,
      shell: process.platform === 'win32',
      stdio: ['ignore', 'pipe', 'pipe']
    });
    const tail: string[] = [];
    const appendOutput = (chunk: Buffer) => {
      for (const line of chunk.toString('utf8').split(/\r?\n/)) {
        if (line.trim()) {
          tail.push(line);
          if (tail.length > 25) {
            tail.shift();
          }
        }
      }
    };
    child.stdout?.on('data', appendOutput);
    child.stderr?.on('data', appendOutput);
    child.once('error', reject);
    child.once('exit', (code) => {
      if (code === 0) {
        resolve();
      } else {
        reject(new Error(`Daemon build failed (exit ${code}):\n${tail.join('\n')}`));
      }
    });
  });
}

export class DaemonSupervisor {
  private readonly options: DaemonSupervisorOptions;
  private child: ChildProcess | null = null;
  private managedDataDir: string | null = null;
  private managedRpcPort: number | null = null;

  constructor(options: DaemonSupervisorOptions) {
    this.options = options;
  }

  async ensureRunning(profile: DaemonConnectionProfile): Promise<{
    profile: DaemonConnectionProfile;
    managed: boolean;
  }> {
    const env = this.options.env ?? process.env;
    if (env.P2PCHAT_NO_AUTO_DAEMON === '1') {
      return { profile, managed: false };
    }
    const host = profile.host.trim() || '127.0.0.1';
    if (host !== '127.0.0.1' && host !== 'localhost') {
      return { profile, managed: false };
    }

    const resolvedDataDir = path.resolve(profile.dataDir);
    if (
      this.child &&
      this.child.exitCode === null &&
      this.managedDataDir === resolvedDataDir &&
      this.managedRpcPort !== null &&
      (await probeDaemonHealth('127.0.0.1', this.managedRpcPort))
    ) {
      return {
        profile: { ...profile, host: '127.0.0.1', rpcPort: this.managedRpcPort, dataDir: resolvedDataDir },
        managed: true
      };
    }

    if (await probeDaemonHealth(host, profile.rpcPort)) {
      try {
        await resolveAuthToken({ ...profile, host, dataDir: resolvedDataDir });
        return { profile: { ...profile, host, dataDir: resolvedDataDir }, managed: false };
      } catch {
        // Healthy daemon belongs to a different data directory or token is unreadable — spawn our own on a free port.
      }
    }

    if (this.child) {
      await this.stop();
    }

    await fs.mkdir(resolvedDataDir, { recursive: true });
    const daemonLibDir = await this.locateDaemonLibDir();
    const javaBin = this.locateJavaBinary(env);
    const rpcPort = await pickFreePort(profile.rpcPort, '127.0.0.1');
    const preferredListenPort = await readConfiguredListenPort(resolvedDataDir);
    const listenPort = await pickFreePort(preferredListenPort, '0.0.0.0');
    const defaultRelay = this.options.defaultRelay ?? DEFAULT_PUBLIC_RELAY;
    const relayArgs = await resolveManagedRelayArgs(resolvedDataDir, env, defaultRelay);

    const args = [
      '-Xmx384m',
      '-cp',
      path.join(daemonLibDir, '*'),
      'com.p2pchat.daemon.DaemonMain',
      '--data-dir',
      resolvedDataDir,
      '--listen-port',
      String(listenPort),
      '--rpc-port',
      String(rpcPort),
      ...relayArgs
    ];

    const outputTail: string[] = [];
    const recordOutput = (chunk: Buffer) => {
      for (const line of chunk.toString('utf8').split(/\r?\n/)) {
        if (line.trim()) {
          outputTail.push(line);
          if (outputTail.length > 30) {
            outputTail.shift();
          }
        }
      }
    };

    const child = spawn(javaBin, args, {
      windowsHide: true,
      stdio: ['ignore', 'pipe', 'pipe']
    });
    child.stdout?.on('data', recordOutput);
    child.stderr?.on('data', recordOutput);

    const spawnFailure: { error: Error | null } = { error: null };
    child.once('error', (err) => {
      spawnFailure.error = err;
    });

    this.child = child;
    this.managedDataDir = resolvedDataDir;
    this.managedRpcPort = rpcPort;

    const deadline = Date.now() + 25_000;
    while (Date.now() < deadline) {
      if (spawnFailure.error) {
        this.clearManagedState(child);
        throw new Error(`Failed to start background daemon (${javaBin}): ${spawnFailure.error.message}`);
      }
      if (child.exitCode !== null) {
        const detail = outputTail.length > 0 ? `\n${outputTail.join('\n')}` : '';
        this.clearManagedState(child);
        throw new Error(`Background daemon exited early (code ${child.exitCode})${detail}`);
      }
      if (await probeDaemonHealth('127.0.0.1', rpcPort, 600)) {
        return {
          profile: { ...profile, host: '127.0.0.1', rpcPort, dataDir: resolvedDataDir },
          managed: true
        };
      }
      await delay(200);
    }

    await this.stop();
    const detail = outputTail.length > 0 ? `\n${outputTail.join('\n')}` : '';
    throw new Error(`Timed out waiting for background daemon to become healthy on port ${rpcPort}${detail}`);
  }

  async stop(): Promise<void> {
    const proc = this.child;
    this.child = null;
    this.managedDataDir = null;
    this.managedRpcPort = null;
    if (!proc || proc.exitCode !== null) {
      return;
    }

    await new Promise<void>((resolve) => {
      let finished = false;
      const done = () => {
        if (!finished) {
          finished = true;
          resolve();
        }
      };
      const timer = setTimeout(() => {
        try {
          if (proc.exitCode === null) {
            proc.kill('SIGKILL');
          }
        } catch {
          // Best-effort forced shutdown.
        }
        done();
      }, 2000);
      proc.once('exit', () => {
        clearTimeout(timer);
        done();
      });
      try {
        proc.kill();
      } catch {
        clearTimeout(timer);
        done();
      }
    });
  }

  private clearManagedState(proc: ChildProcess): void {
    if (this.child === proc) {
      this.child = null;
      this.managedDataDir = null;
      this.managedRpcPort = null;
    }
  }

  private async locateDaemonLibDir(): Promise<string> {
    if (this.options.isPackaged) {
      const packagedDir = path.join(this.options.resourcesPath, 'daemon', 'lib');
      if (await hasJarFiles(packagedDir)) {
        return packagedDir;
      }
      throw new Error(`Bundled daemon libraries not found at "${packagedDir}"`);
    }

    const devDir = path.join(this.options.repoRootDir, 'node-daemon', 'build', 'install', 'node-daemon', 'lib');
    if (await hasJarFiles(devDir)) {
      return devDir;
    }

    const gradlew = process.platform === 'win32' ? 'gradlew.bat' : './gradlew';
    await runCommand(gradlew, [':node-daemon:installDist', '--no-daemon'], this.options.repoRootDir);
    if (await hasJarFiles(devDir)) {
      return devDir;
    }
    throw new Error(`Daemon distribution built, but no jars found in "${devDir}"`);
  }

  private locateJavaBinary(env: NodeJS.ProcessEnv): string {
    const javaExe = process.platform === 'win32' ? 'java.exe' : 'java';
    const candidates: string[] = [
      path.join(this.options.resourcesPath, 'jre', 'bin', javaExe),
      path.join(this.options.repoRootDir, 'client-desktop', 'build-resources', 'jre', 'bin', javaExe)
    ];
    if (env.JAVA_HOME?.trim()) {
      candidates.push(path.join(env.JAVA_HOME.trim(), 'bin', javaExe));
    }
    for (const candidate of candidates) {
      if (fsSync.existsSync(candidate)) {
        return candidate;
      }
    }
    return 'java';
  }
}

async function hasJarFiles(dir: string): Promise<boolean> {
  try {
    const entries = await fs.readdir(dir);
    return entries.some((name) => name.endsWith('.jar'));
  } catch {
    return false;
  }
}
