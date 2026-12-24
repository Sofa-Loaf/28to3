/* Set signalUrl after the signaling process is hosted on wss://.
   Leave empty to use local defaults: same-origin /signal on the phone,
   or ws://<page-host>:8788 during local development. */
window.CABIN_CAST_CONFIG = {
  signalUrl: "",
  localPort: 8787,
  signalPort: 8788,
};
