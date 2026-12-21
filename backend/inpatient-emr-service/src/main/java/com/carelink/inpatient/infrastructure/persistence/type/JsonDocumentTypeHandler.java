package com.carelink.inpatient.infrastructure.persistence.type;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;

/**
 * JSON 列按文档写入。H2 的 setString 会把文本再包成 JSON 字符串，MySQL 则直接接受文本。
 */
public class JsonDocumentTypeHandler extends BaseTypeHandler<String> {

    @Override
    public void setNonNullParameter(PreparedStatement ps, int index, String parameter, JdbcType jdbcType)
            throws SQLException {
        if (h2(ps)) {
            try {
                Object value = Class.forName("org.h2.value.ValueJson")
                        .getMethod("fromJson", String.class)
                        .invoke(null, parameter);
                ps.setObject(index, value);
                return;
            } catch (ReflectiveOperationException ex) {
                throw new SQLException("H2 JSON 绑定失败", ex);
            }
        }
        ps.setString(index, parameter);
    }

    @Override
    public String getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return rs.getString(columnName);
    }

    @Override
    public String getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return rs.getString(columnIndex);
    }

    @Override
    public String getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return cs.getString(columnIndex);
    }

    private static boolean h2(PreparedStatement ps) throws SQLException {
        String name = ps.getConnection().getMetaData().getDatabaseProductName();
        return name != null && name.toLowerCase(Locale.ROOT).contains("h2");
    }
}
