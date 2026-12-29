-- Export STORED SCORES joined with reviewer labels for calibration (no media, no frames). Run read-only, on a replica if you have one.
-- review_labels entries look like 'SEXUAL:CONFIRMED' / 'VIOLENCE:FALSE_POSITIVE' (set via POST /api/v1/admin/moderation/safety/{id}/labels).
\copy (
  SELECT m.asset_id, m.surface, split_part(l, ':', 1) AS category, split_part(l, ':', 2) AS label,
         (SELECT max(score) FROM moderation_model_results r WHERE r.asset_id = m.asset_id AND r.model_name = 'image-scorer') AS first_score,
         (SELECT max(score) FROM moderation_model_results r WHERE r.asset_id = m.asset_id AND r.model_name = 'shieldgemma-2-4b-it'
                 AND r.category = split_part(l, ':', 1)) AS sg2_score
  FROM media_moderation m, unnest(m.review_labels) AS l
  WHERE m.scanned_at > now() - interval '90 days'
) TO 'scores_labelled.csv' WITH CSV HEADER
