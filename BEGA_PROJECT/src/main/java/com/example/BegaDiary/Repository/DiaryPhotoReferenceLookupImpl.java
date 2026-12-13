package com.example.BegaDiary.Repository;

import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

class DiaryPhotoReferenceLookupImpl implements DiaryPhotoReferenceLookup {
    private final JdbcTemplate jdbc;
    private volatile List<String> photoColumns;

    DiaryPhotoReferenceLookupImpl(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public long countPossiblePhotoReferences(String escapedSubstring) {
        List<String> columns = photoColumns;
        if (columns == null) {
            columns = discoverPhotoColumns();
            photoColumns = columns;
        }
        String[] predicates = columns.stream().map(column -> column + " LIKE ? ESCAPE '!'").toArray(String[]::new);
        String sql = "SELECT COUNT(*) FROM bega_diary_photo_urls WHERE " + String.join(" OR ", predicates);
        Object[] patterns = columns.stream().map(column -> "%" + escapedSubstring + "%").toArray();
        return jdbc.queryForObject(sql, Long.class, patterns);
    }

    private List<String> discoverPhotoColumns() {
        // Inspect the table resolved by this datasource. Older Oracle tables may have both column spellings.
        List<String> columns = jdbc.query("SELECT * FROM bega_diary_photo_urls WHERE 1 = 0",
                (ResultSetExtractor<List<String>>) result -> {
                    ResultSetMetaData metadata = result.getMetaData();
                    List<String> available = new ArrayList<>(2);
                    for (int index = 1; index <= metadata.getColumnCount(); index++) {
                        String name = metadata.getColumnName(index);
                        if ("photo_url".equalsIgnoreCase(name)) {
                            available.add("photo_url");
                        } else if ("photo_urls".equalsIgnoreCase(name)) {
                            available.add("photo_urls");
                        }
                    }
                    return List.copyOf(available);
                });
        if (columns == null || columns.isEmpty()) {
            throw new IllegalStateException("Diary photo reference columns are missing");
        }
        return columns;
    }
}
