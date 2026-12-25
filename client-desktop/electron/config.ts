import * as fs from 'node:fs/promises';
import * as os from 'node:os';
import * as path from 'node:path';
import type { DaemonConnectionProfile } from '../shared/types';

export const DEFAULT_PUBLIC_RELAY =
  '/ip4/130.210.125.14/tcp/9100/p2p/12D3KooWQJwoJjfuvVkWwLcjrj5TnhBWTXdPG5dMoWQHJxJB4hFm';

export function defaultProfile(env: NodeJS.ProcessEnv = process.env, argv: string[] = process.argv): DaemonConnectionProfile {
  const defaultDataDir = env.P2PCHAT_DATA_DIR || path.join(os.homedir(), '.p2p-chat');
  const envPort = env.P2PCHAT_RPC_PORT ? Number.parseInt(env.P2PCHAT_RPC_PORT, 10) : NaN;
  const parsed: DaemonConnectionProfile = {
    host: env.P2PCHAT_HOST?.trim() || '127.0.0.1',
    rpcPort: Number.isInteger(envPort) && envPort > 0 && envPort <= 65535 ? envPort : 9400,
    dataDir: defaultDataDir
  };

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--rpc-port' && argv[i + 1]) {
      const port = Number.parseInt(argv[++i], 10);
      if (Number.isInteger(port) && port > 0 && port <= 65535) {
        parsed.rpcPort = port;
      }
    } else if (arg.startsWith('--rpc-port=')) {
      const port = Number.parseInt(arg.slice('--rpc-port='.length), 10);
      if (Number.isInteger(port) && port > 0 && port <= 65535) {
        parsed.rpcPort = port;
      }
    } else if (arg === '--data-dir' && argv[i + 1]) {
      parsed.dataDir = path.resolve(argv[++i]);
    } else if (arg.startsWith('--data-dir=')) {
      parsed.dataDir = path.resolve(arg.slice('--data-dir='.length));
    } else if (arg === '--token-file' && argv[i + 1]) {
      parsed.tokenFile = path.resolve(argv[++i]);
    } else if (arg === '--token' && argv[i + 1]) {
      parsed.token = argv[++i];
    } else if (arg === '--host' && argv[i + 1]) {
      parsed.host = argv[++i];
    }
  }

  return parsed;
}

export async function resolveAuthToken(profile: DaemonConnectionProfile): Promise<string> {
  if (profile.token && profile.token.trim().length > 0) {
    return profile.token.trim();
  }
  const tokenPath = profile.tokenFile
    ? path.resolve(profile.tokenFile)
    : path.join(path.resolve(profile.dataDir), 'rpc-token');
  let raw: string;
  try {
    raw = await fs.readFile(tokenPath, 'utf8');
  } catch (err) {
    const code = (err as NodeJS.ErrnoException).code;
    throw new Error(
      `Could not read daemon RPC token at "${tokenPath}" (${code ?? 'IO error'}). Make sure node-daemon is running for that data directory.`
    );
  }
  const trimmed = raw.trim();
  if (!trimmed) {
    throw new Error(`RPC token file "${tokenPath}" is empty.`);
  }
  return trimmed;
}
