# Archived document-artwork study

This is a historical prompt and subject manifest. The production UI no longer
serves these assets. The output paths below were removed together with the
obsolete application taxonomy; preserved screenshots under `design/` remain
available as art-direction references.

## Selected direction: The Master Builder's Plate

Source visual truth: `design/references/master-builders-plate-reference.png`.

The study generated 1536 × 1024 narrative engineering plates set before 1800. The visual language is an intricate eighteenth-century copperplate
engraving with restrained hand colour on ivory rag paper: oblique bird's-eye
construction scenes, real human work, precise hatchwork, warm timber, masonry,
hemp rope, and small moments of cooperation. The interface around the artwork
remains formal and factual; the plate supplies the human, beautiful counterpoint.

The exact page or application name is rendered once inside the physical world
of the scene—incised into masonry, carved into a timber lintel, set into a press,
or painted onto a period object in correct perspective. It is never a floating
caption, title card, logo, single initial, or monogram. No other readable text,
numbers, signatures, logos, or watermarks are allowed.

All people, clothing, tools, vehicles, structures, and mechanisms must be
plausible before 1800. Never show steam locomotives, modern steel track,
telegraph poles, electricity, engines, hard hats, concrete, plastic, screens,
modern buildings, modern clothing, or futuristic imagery. The setting need not
be Nordic. Do not bake borders or rounded corners into the raster. Keep the
name and primary action in the central horizontal band so a shallow hero crop
still reads.

## Historical page narratives and removed output paths

| Page               | Narrative subject and name integration                                                                                                                                                                                    | Output                                                                    |
| ------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------- |
| Knowledge          | A grand archive-and-survey workshop where cartographers, binders, messengers, and librarians connect maps, ledgers, drawers, and evidence bundles; `Knowledge` is incised across the central archive gallery lintel.          | `apps/web/public/visuals/archive/knowledge-home.png`                      |
| ETJ2               | An advance-planning chamber where surveyors lay future routes across a relief table while clerks seal notices and couriers prepare their delivery; `ETJ2` is engraved into the central stone planning table.              | `apps/web/public/visuals/archive/applications/app-etj2.png`               |
| KUPLA              | A posting yard where coach drivers receive route folios, study waypoints with a dispatcher, inspect their wagons, and prepare to depart; `KUPLA` is carved into the central departure-gate lintel.                        | `apps/web/public/visuals/archive/applications/app-etj2-kupla.png`         |
| Infra API          | Survey crews map bridges, roads, culverts, gradients, and boundaries into one connected topology while clerks relay measured records; `Infra API` is incised into the central masonry survey monument.                    | `apps/web/public/visuals/archive/applications/app-infra-api.png`          |
| JETI               | A public notice and planning hall where clerks arrange route plans, messengers exchange sealed notices, and planners review future works; `JETI` is carved above the central notice gallery.                              | `apps/web/public/visuals/archive/applications/app-jeti.png`               |
| Koju API           | A wagon yard where a yardmaster assembles a precise sequence of passenger, goods, and supply wagons while clerks tally the composition; `Koju API` is carved across the main coupling gantry.                             | `apps/web/public/visuals/archive/applications/app-koju-api.png`           |
| Kuljettajantuloste | A print workshop producing route folios that are checked, folded, sealed, and handed directly to waiting drivers; `Kuljettajantuloste` is cut into the great press crossbeam.                                             | `apps/web/public/visuals/archive/applications/app-kuljettajantuloste.png` |
| Kulku API          | Craftspeople operate a mechanically interlocked set of timber gates at a branching wagonway while dispatchers coordinate safe movement through the junction; `Kulku API` is carved into the central locking-gate beam.    | `apps/web/public/visuals/archive/applications/app-kulku-api.png`          |
| KUPLA API          | Couriers move sealed route packets through a controlled exchange between a dispatch house and drivers in a departure yard; `KUPLA API` is engraved into the stone transfer-arch keystone course.                          | `apps/web/public/visuals/archive/applications/app-kupla-api.png`          |
| KUPLA Server       | An old route archive where clerks retrieve driver folios from drawers and serve them through a worn counter, with one disused wing quietly closed; `KUPLA Server` is carved into the weathered archive lintel.            | `apps/web/public/visuals/archive/applications/app-kupla-server.png`       |
| Lähtö API          | At a fortified city gate at dawn, a dispatcher checks a sealed departure permit, records an exception, and releases a waiting convoy; `Lähtö API` is incised into the departure arch.                                     | `apps/web/public/visuals/archive/applications/app-lahto-api.png`          |
| LIIKE              | A capacity-and-timetable hall overlooking a busy wagonway junction, where planners allocate routes and times with clocks, tokens, and a large route table; `LIIKE` is engraved across the central gallery parapet.        | `apps/web/public/visuals/archive/applications/app-liike.png`              |
| LOKI               | A traffic watchtower where observers track several moving wagon convoys and calculate safe meeting points using maps, sandglasses, dividers, and messengers; `LOKI` is carved into the tower's stone parapet.             | `apps/web/public/visuals/archive/applications/app-loki.png`               |
| Raivari API        | An infrastructure inspection expedition measuring a timber bridge, culvert, retaining wall, and wagonway while a clerk records each asset; `Raivari API` is incised into the bridge parapet.                              | `apps/web/public/visuals/archive/applications/app-raivari-api.png`        |
| RUMA Android       | A field foreman uses a compact bound work ledger while crews repair a wooden wagonway, mark a protected work zone, and coordinate tools and materials; `RUMA Android` is carved across the worksite gate lintel.          | `apps/web/public/visuals/archive/applications/app-ruma-android.png`       |
| RUMA Server        | A master works office coordinates several track-work sites through maps, ledgers, messengers, material stores, and dispatch drawers; `RUMA Server` is incised into the central works-office arch.                         | `apps/web/public/visuals/archive/applications/app-ruma-server.png`        |
| Siideri            | A water-powered record mill moves infrastructure surveys through copying, checking, binding, and export to waiting couriers as one continuous production line; `Siideri` is carved into the mill's central sluice bridge. | `apps/web/public/visuals/archive/applications/app-siideri.png`            |
| Trakedia           | A public infrastructure map room connected to an active survey yard, where crews bring measurements to draftspeople who update a large track plan; `Trakedia` is engraved into the central plan-table edge.               | `apps/web/public/visuals/archive/applications/app-trakedia.png`           |
| Valitus API        | A relay of couriers carries sealed delivery requests between post houses, ending with a recipient acknowledging the notice before witnesses; `Valitus API` is carved into the final post-house arch.                      | `apps/web/public/visuals/archive/applications/app-valitus-api.png`        |

## Historical generation prompt contract

Use case: `historical-scene`.

Attach `design/references/master-builders-plate-reference.png` as the primary
art-direction reference and `design/archive-kupla-desktop.png` only as a hero
crop/scale reference. Generate each asset independently. State the exact text
verbatim and spell it character by character when it contains diacritics,
spaces, or numerals. Validate the subject, exact lettering, pre-1800 constraint,
central crop, and absence of extra text before preserving a new study asset.
