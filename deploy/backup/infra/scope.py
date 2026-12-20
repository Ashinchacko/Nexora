"""Policy classification shared by the installer and job dispatcher."""


def is_root_job(job):
    if job.get("source") != "/":
        return False
    source = job.get("source_identity")
    destination = job.get("destination_identity")
    if (not isinstance(source, dict) or not isinstance(destination, dict)
            or source.get("fstype") != "btrfs" or destination.get("fstype") != "btrfs"):
        return False
    target = job.get("destination")
    if job.get("kind") == "snapshot":
        return target == "/" and source == destination
    return (job.get("kind") == "btrfs" and isinstance(target, str) and target.startswith("/")
            and target != "/" and destination.get("fsroot") == "/"
            and bool(source.get("uuid")) and bool(destination.get("uuid"))
            and source["uuid"] != destination["uuid"])
