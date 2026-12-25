import * as fs from 'node:fs/promises';
import * as http from 'node:http';
import * as os from 'node:os';
import * as path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { DEFAULT_PUBLIC_RELAY } from '../electron/config';
import {
  DaemonSupervisor,
  discoverJdk21Home,
  probeDaemonHealth,
  readJdkMajorVersion,
  resolveManagedRelayArgs
} from '../electron/daemonSupervisor';

const tempDirs: string[] = [];
const servers: http.Server[] = [];

afterEach(async () => {
  while (servers.length > 0) {
    const server = servers.pop()!;
    await new Promise<void>((resolve) => server.close(() => resolve()));
  }
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()!;
    await fs.rm(dir, { recursive: true, force: true });
  }
});

describe('daemonSupervisor relay args and health attachment', () => {
  it('uses default public relay unless overridden by config.json or P2PCHAT_RELAY', async () => {
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'p2p-sup-relay-'));
    tempDirs.push(dir);

    expect(await resolveManagedRelayArgs(dir, {}, DEFAULT_PUBLIC_RELAY)).toEqual([
      '--relay',
      DEFAULT_PUBLIC_RELAY
    ]);

    expect(
      await resolveManagedRelayArgs(dir, { P2PCHAT_RELAY: 'none' }, DEFAULT_PUBLIC_RELAY)
    ).toEqual([]);

    expect(
      await resolveManagedRelayArgs(
        dir,
        { P2PCHAT_RELAY: '/ip4/1.2.3.4/tcp/9100/p2p/R1, /ip4/5.6.7.8/tcp/9100/p2p/R2' },
        DEFAULT_PUBLIC_RELAY
      )
    ).toEqual([
      '--relay',
      '/ip4/1.2.3.4/tcp/9100/p2p/R1',
      '--relay',
      '/ip4/5.6.7.8/tcp/9100/p2p/R2'
    ]);

    await fs.writeFile(
      path.join(dir, 'config.json'),
      JSON.stringify({ relays: [{ multiaddr: '/ip4/9.9.9.9/tcp/9100/p2p/Custom' }] }),
      'utf8'
    );
    expect(await resolveManagedRelayArgs(dir, {}, DEFAULT_PUBLIC_RELAY)).toEqual([]);
  });

  it('probes /health and attaches to an existing matching external daemon', async () => {
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'p2p-sup-health-'));
    tempDirs.push(dir);
    await fs.writeFile(path.join(dir, 'rpc-token'), 'test-token', 'utf8');

    const server = http.createServer((req, res) => {
      if (req.url === '/health') {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ status: 'ok', state: 'READY' }));
        return;
      }
      res.writeHead(404);
      res.end();
    });
    servers.push(server);
    await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
    const addr = server.address();
    if (!addr || typeof addr !== 'object') {
      throw new Error('Expected TCP address');
    }

    expect(await probeDaemonHealth('127.0.0.1', addr.port)).toBe(true);

    const supervisor = new DaemonSupervisor({
      isPackaged: false,
      resourcesPath: dir,
      repoRootDir: dir,
      env: {}
    });
    const result = await supervisor.ensureRunning({
      host: '127.0.0.1',
      rpcPort: addr.port,
      dataDir: dir
    });
    expect(result.managed).toBe(false);
    expect(result.profile.rpcPort).toBe(addr.port);
  });

  it('skips JDK 17 JAVA_HOME and selects JDK 21 from search roots', async () => {
    const root = await fs.mkdtemp(path.join(os.tmpdir(), 'p2p-sup-jdk-'));
    tempDirs.push(root);

    const makeFakeJdk = async (name: string, version: string) => {
      const home = path.join(root, name);
      await fs.mkdir(path.join(home, 'bin'), { recursive: true });
      await fs.writeFile(path.join(home, 'release'), `JAVA_VERSION="${version}"\n`, 'utf8');
      await fs.writeFile(path.join(home, 'bin', 'java'), '', 'utf8');
      await fs.writeFile(path.join(home, 'bin', 'java.exe'), '', 'utf8');
      return home;
    };

    const jdk17 = await makeFakeJdk('jdk-17.0.21', '17.0.21');
    const jdk21 = await makeFakeJdk('jdk-21.0.11', '21.0.11');
    await makeFakeJdk('jdk-25.0.0', '25.0.0');

    expect(readJdkMajorVersion(jdk17)).toBe(17);
    expect(readJdkMajorVersion(jdk21)).toBe(21);

    const selected = discoverJdk21Home({ JAVA_HOME: jdk17 }, [root]);
    expect(selected).toBe(jdk21);
  });
});
