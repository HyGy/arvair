# NOTICE

ARVAIR is a derivative work based on [Organic Maps](https://organicmaps.app),
licensed under the Apache License, Version 2.0 (see `LICENSE`).

```
Copyright 2020 My.com B.V. (Mail.Ru Group)
Copyright 2020-2026 Organic Maps Contributors
Copyright 2026 hygy (ARVAIR additions: WiFi Direct/streaming layer, HUD, and
related Android integration code, see `modified-files.patch` and `overlay/`)
```

Per the Organic Maps `NOTICE` file's attribution requirement, this project
keeps the original, unmodified "About" and main-menu attribution to the
Organic Maps Project (visible in-app), including a clickable link to
<https://organicmaps.app>. Only the app's own name/icon and application ID
were overridden (see `README.md` for why), not the upstream attribution.

Binary map data (`.mwm` files), if used, is licensed separately under ODbL —
see Organic Maps' own `DATA_LICENSE.txt`. This repository does not contain
any map data.

## What this project adds

ARVAIR adds a from-scratch, independently-implemented streaming layer (WiFi
Direct pairing, a custom video encoder, and a reverse-engineered display
protocol client) that mirrors Organic Maps' live map/navigation view to
certain aftermarket motorcycle dashboards that expose a WiFi Direct video
receiver (the kind of hardware found on some RIEJU models, among others).

## Interoperability disclaimer

The dashboard communication protocol used here was determined solely by
observing and analyzing the WiFi Direct network traffic and behavior of the
dashboard hardware and its official companion app, for the sole purpose of
achieving interoperability with that hardware — no proprietary source code,
internal identifiers, or copyrighted material from any third-party
application is reproduced, included, or distributed in this repository.

## Trademark disclaimer

"ARVAIR" is an independent, community project. It is not affiliated with,
endorsed by, or sponsored by RIEJU, Mail.Ru Group, the Organic Maps Project,
or any dashboard hardware manufacturer. Any product or brand names mentioned
are used solely to describe hardware/software compatibility (nominative use).

## Upstream base

This fork is based on Organic Maps commit
`ed44657d4ac44f16ab350535f302291b5ac72b3a` (2026-07-11). See `README.md` for
build instructions from a clean upstream checkout plus this overlay.
