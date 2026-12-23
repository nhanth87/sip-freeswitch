/* EPC console helpers (Alpine data components). In-page confirmation only:
   the pages never call window.confirm. */
(function () {
  function register() {
    Alpine.data('epcConfirm', () => ({
      open: false,
      ack: false,
      toggle() {
        this.open = !this.open;
        if (!this.open) this.ack = false;
      },
      close() {
        this.open = false;
        this.ack = false;
      }
    }));
  }
  document.addEventListener('alpine:init', register);
})();
