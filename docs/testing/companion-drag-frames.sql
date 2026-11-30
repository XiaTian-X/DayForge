-- trace_processor query -f docs/testing/companion-drag-frames.sql comparison.pftrace
-- Each row is a surface frame from the target process during its actual drag marker.
-- Retain layer names and raw jank classifications. No rows means no attributable evidence.
WITH drag AS (
  SELECT p.upid, s.ts, s.dur
  FROM slice s JOIN thread_track t ON t.id = s.track_id
  JOIN thread th USING (utid) JOIN process p ON p.upid = th.upid
  WHERE s.name = 'DF.companion.full.drag' AND s.dur > 0 AND p.name = 'com.dayforge.testbed'
)
SELECT f.surface_frame_token, f.display_frame_token, f.layer_name, f.ts, f.dur,
       f.jank_type, f.on_time_finish, f.present_type
FROM drag JOIN actual_frame_timeline_slice f ON f.upid = drag.upid
WHERE f.ts >= drag.ts AND f.ts < drag.ts + drag.dur AND f.dur > 0
ORDER BY f.ts, f.layer_name;
