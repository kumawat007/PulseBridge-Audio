import { createRoot } from 'react-dom/client';
import App from './App.tsx';
import './index.css';

// Prevent third-party browser extension injections (e.g. MetaMask / request interceptors)
// from bubbling unhandled extension-only errors into the application error surface.
const isExtensionOrigin = (text?: string) =>
  typeof text === 'string' &&
  (text.includes('chrome-extension://') || text.includes('moz-extension://'));

window.addEventListener(
  'error',
  (event) => {
    if (isExtensionOrigin(event.filename) || isExtensionOrigin(event.error?.stack)) {
      event.preventDefault();
      event.stopImmediatePropagation();
    }
  },
  true
);

window.addEventListener(
  'unhandledrejection',
  (event) => {
    const stack =
      event.reason && typeof event.reason === 'object' && 'stack' in event.reason
        ? String((event.reason as { stack?: unknown }).stack)
        : '';
    if (isExtensionOrigin(stack)) {
      event.preventDefault();
      event.stopImmediatePropagation();
    }
  },
  true
);

if ('serviceWorker' in navigator) {
  window.addEventListener('load', () => {
    navigator.serviceWorker.register('/sw.js').catch(() => {
      // Service worker registration is best-effort in sandboxed contexts
    });
  });
}

createRoot(document.getElementById('root')!).render(<App />);
