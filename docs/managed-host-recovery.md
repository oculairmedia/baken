# Managed host crash recovery

Restart the host with `--mode reopen`. A new root whose core store has not been created can finish provisioning on reopen. If initialization left a partial store, reopen refuses because there is no durable store identity to compare.

Preserve the old root. If you have confirmed it contains no agent data, provision a new host in a separate empty location with `--mode provision`. If there is agent data or you cannot establish that the root is empty, do not delete files or clear the dirty marker; retain the root for recovery from backup.

Run the managed host in a dedicated cgroup v2 service or scope. If reopen reports a survivor, stop the old service or scope and retry after its processes exit.
