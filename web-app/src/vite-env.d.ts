/// <reference types="vite/client" />
interface ImportMetaEnv { readonly VITE_MOCK?: string }
interface ImportMeta { readonly env: ImportMetaEnv }
/** Names this build (vite.config.ts): a persisted query snapshot from another build is discarded. */
declare const __BUILD_ID__: string
