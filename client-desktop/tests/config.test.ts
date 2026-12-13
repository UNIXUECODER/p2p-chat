import * as fs from 'node:fs/promises';
import * as os from 'node:os';
import * as path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import { defaultProfile, resolveAuthToken } from '../electron/config';

const tempDirs: string[] = [];

afterEach(async () => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()!;
    await fs.rm(dir, { recursive: true, force: true });
  }
});

describe('electron config & rpc-token resolution', () => {
  it('parses CLI flags and P2PCHAT_DATA_DIR / P2PCHAT_RPC_PORT', () => {
    const fromEnv = defaultProfile({
      P2PCHAT_DATA_DIR: '/tmp/from-env',
      P2PCHAT_RPC_PORT: '9405',
      P2PCHAT_HOST: '127.0.0.2'
    }, ['electron', '.']);
    expect(fromEnv.rpcPort).toBe(9405);
    expect(fromEnv.host).toBe('127.0.0.2');

    const profile = defaultProfile(
      { P2PCHAT_DATA_DIR: '/tmp/from-env', P2PCHAT_RPC_PORT: '9405' },
      ['electron', '.', '--rpc-port=9402', '--data-dir', '/tmp/override', '--host', '127.0.0.1']
    );
    expect(profile.host).toBe('127.0.0.1');
    expect(profile.rpcPort).toBe(9402);
    expect(profile.dataDir).toBe(path.resolve('/tmp/override'));
  });

  it('reads trimmed rpc-token from dataDir and fails clearly when missing', async () => {
    const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'p2p-desktop-cfg-'));
    tempDirs.push(dir);
    await fs.writeFile(path.join(dir, 'rpc-token'), '  deadbeef01  \n', 'utf8');

    const token = await resolveAuthToken({ host: '127.0.0.1', rpcPort: 9400, dataDir: dir });
    expect(token).toBe('deadbeef01');

    const missingDir = path.join(dir, 'nope');
    await expect(
      resolveAuthToken({ host: '127.0.0.1', rpcPort: 9400, dataDir: missingDir })
    ).rejects.toThrow(/rpc-token/);
  });
});
