-- Global Balance MU scrub: clear micro-upgrade progress; keep ownership.
UPDATE garage_items
SET micro_upgrade_levels = NULL,
    xt_unlocked = 0
WHERE DTYPE IN ('weapon', 'hull')
  AND (micro_upgrade_levels IS NOT NULL OR xt_unlocked <> 0);