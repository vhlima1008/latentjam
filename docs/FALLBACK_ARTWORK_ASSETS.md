# Fallback artwork assets

The backend bundles a small set of licensed musical backgrounds under `backend/src/main/resources/metadata/fallback/`. They are used only after the artwork resolver finds no usable real image for the entity or its related local album, tracks, or artist. A track associated with an album reuses that album's resolved artwork instead of generating a separate track background. The selected background is deterministic per local entity, cropped to a square, tinted and darkened, then overlaid with the album or standalone-track title and artist. Artist avatars use a generated background without baked text; the UI places the monogram over it. Real artist photos are never composited into generated backgrounds.

| Local asset | Source and creator | License |
| --- | --- | --- |
| `commons-concert-crowd.jpg` | [Crowd at Tokio Hotel concert at Christopher Street Day Berlin 2023-07-22 17.jpg](https://commons.wikimedia.org/wiki/File:Crowd_at_Tokio_Hotel_concert_at_Christopher_Street_Day_Berlin_2023-07-22_17.jpg), Leonhard Lenz (GPSLeo) | [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) |
| `commons-concert-stage.jpg` | [Le Badaboum Paris concert stage.jpg](https://commons.wikimedia.org/wiki/File:Le_Badaboum_Paris_concert_stage.jpg), Shawndeney | [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) |
| `commons-music-instruments.jpg` | [Music-technology-guitar-microphone-studio-amplifier-846852-pxhere.jpg](https://commons.wikimedia.org/wiki/File:Music-technology-guitar-microphone-studio-amplifier-846852-pxhere.jpg), rafabendo | [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) |
| `commons-stage-crowd.jpg` | [Spring weekend 2024 - Jumbotronand speakers setup.jpg](https://commons.wikimedia.org/wiki/File:Spring_weekend_2024_-_Jumbotronand_speakers_setup.jpg), Quick-ease2020 | [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/) |

Commons `imageinfo` metadata and each file page were checked before bundling. The CC0 assets are distributed with their source/creator recorded for provenance. For the CC BY 4.0 asset, the generated artwork DTO keeps the author credit, source page and license URL. Generated artwork records that LatentJam cropped, tinted and composited the generic musical background. None of these assets is presented as original album art or as a photo of the local artist.
