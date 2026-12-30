-- V35.1: V7 only allowed OCTOPRINT and OTHER, so saving a printer with one of the newer PrinterProvider values failed.
ALTER TABLE public.printers DROP CONSTRAINT IF EXISTS chk_printers_provider;
ALTER TABLE public.printers ADD CONSTRAINT chk_printers_provider
    CHECK (provider IN ('OCTOPRINT', 'ELEGOO_SATURN_RESIN', 'CHITU_MANAGER_LAN', 'USB_MANUAL', 'OTHER'));
