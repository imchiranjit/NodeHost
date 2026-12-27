# Adaptive bitrate configuration

Use up to four video representations on a phone. Each specifies a height and video bitrate in kbps. Heights remain within the source's display dimensions unless upscaling is explicitly enabled via the API. The default is one rendition capped at 720 pixels in height. The encoder preserves aspect ratio with even dimensions.

All representations in a job share an output frame rate and segment duration. For example, an authorized 720p source can use heights of 720, 480 and 360 with progressively lower bitrates. The HLS master and DASH MPD expose each representation for the player. Successful generation alone does not establish adaptation behavior. [Device playback checks](Device_Test_Results_V0.9.0.md)
