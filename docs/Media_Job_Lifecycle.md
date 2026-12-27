# Media job lifecycle

A media request creates a persistent job ID. The coordinator advances through queued, validating, preparing input, probing, processing and finalizing. A successful job has a completed state only after output verification and publication. A failed job exposes an error category and a native exit status when available.

A cancellation request applies to the selected job instance. It closes the current launcher's control pipe, which signals its child process group and reaps it. Further phases check cancellation before starting. Workers delete their own staging directories. With **Keep incomplete files** selected, surviving artifacts remain in the staging cache and cannot be served as completed output.

Media jobs and serving use the existing foreground service. UI recreation reloads the current jobs. After process death, unfinished jobs are recorded as interrupted. Retrying creates a new ID and reads the input again.

One media job is allowed by default. Media Tools lets users set a limit of one or two, FFmpeg threads per encoder, a storage limit and time bound. FFmpeg thread settings constrain parallelism within supported components. Diagnostics avoid reporting untrusted metadata as log text.
