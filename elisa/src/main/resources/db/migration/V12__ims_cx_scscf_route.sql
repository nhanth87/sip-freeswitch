-- Cx S-CSCF name + Diameter route stored at MAR (TS 29.228 §6.3.1 step 5: the HSS
-- stores the S-CSCF name received in the request; §8.1.1: the "Diameter client
-- address" of the S-CSCF is compared before a server-initiated RTR).
-- Origin-Host is that client address and the Destination-Host of RTR/PPR
-- (RFC 6733 §6.1.3); it is not necessarily the host inside Server-Name.
-- One row per private/public identity pair of the HSS-lite subscription.
create table if not exists ims_cx_scscf_route (
  impi          varchar(255) not null,
  impu          varchar(255) not null default '',
  scscf_name    varchar(512) not null,
  origin_host   varchar(255),
  origin_realm  varchar(255),
  updated_at    timestamptz not null default now(),
  primary key (impi, impu)
);
comment on table ims_cx_scscf_route is
  'S-CSCF name + Origin-Host/Realm route per IMPI/IMPU, stored at Cx MAR (TS 29.228 §6.3.1 step 5, §8.1.1)';
comment on column ims_cx_scscf_route.scscf_name is
  'Server-Name received at MAR: the S-CSCF name stored by the HSS';
comment on column ims_cx_scscf_route.origin_host is
  'Origin-Host of the S-CSCF dialogue (Diameter client address); RTR/PPR Destination-Host';
comment on column ims_cx_scscf_route.origin_realm is
  'Origin-Realm of the S-CSCF dialogue; RTR/PPR Destination-Realm';
