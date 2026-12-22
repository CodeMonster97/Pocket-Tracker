// Minimal, locked-down bridge for the renderer. The dashboard gets one API
// request function; it cannot access Node, the filesystem, or arbitrary URLs.
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('pfDesktop', {
  isDesktop: true,
  platform: process.platform,
  apiRequest: (request) => ipcRenderer.invoke('pf-api-request', request),
});
