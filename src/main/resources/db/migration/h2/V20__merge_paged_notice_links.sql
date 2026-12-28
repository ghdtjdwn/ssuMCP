-- H2 mirror of the PostgreSQL migration.
-- The school site puts the listing page number in every notice link (&paged=N), so one notice got a
-- new row each time it moved to another listing page. Keep the newest row of each notice, then drop
-- the page number. The deletes come first, so no rewritten link can meet a duplicate.
DELETE FROM notice_index
WHERE id IN (
    SELECT id
    FROM (
        SELECT id,
               ROW_NUMBER() OVER (
                   PARTITION BY REGEXP_REPLACE(link, '&paged=[0-9]+', '', 'g')
                   ORDER BY indexed_at DESC, id DESC
               ) AS newest_first
        FROM notice_index
    ) ranked
    WHERE newest_first > 1
);

UPDATE notice_index
SET link = REGEXP_REPLACE(link, '&paged=[0-9]+', '', 'g')
WHERE link LIKE '%&paged=%';
