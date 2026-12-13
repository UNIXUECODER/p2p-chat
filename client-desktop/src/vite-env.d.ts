/// <reference types="vite/client" />
import type { P2pBridgeApi } from '../shared/types';

declare global {
  interface Window {
    p2pBridge: P2pBridgeApi;
  }
}

export {};
