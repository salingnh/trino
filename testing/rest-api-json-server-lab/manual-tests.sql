SHOW CATALOGS;
SHOW TABLES FROM rest.default;
SELECT * FROM rest.default.posts ORDER BY id;
SELECT * FROM rest.default.comments ORDER BY id;
SELECT * FROM rest.default.profile;
SELECT id, title FROM rest.default.posts WHERE id = '2';
SELECT id, views FROM rest.default.posts WHERE views = 200;
SELECT p.id, p.title, count(c.id) AS comment_count
FROM rest.default.posts p
LEFT JOIN rest.default.comments c ON p.id = c.post_id
GROUP BY p.id, p.title
ORDER BY p.id;
SELECT node_id, metric, value FROM rest.system.runtime_metrics ORDER BY node_id, metric;
