#!/usr/bin/env ruby
# Host-side SQLite smoke test, not a substitute for Android MigrationTestHelper/device tests.
require 'json'
require 'open3'

root = File.expand_path('..', __dir__)
schemas = File.join(root, 'core/database/schemas/com.shadow.media.database.ShadowMediaDatabase')
if ARGV.first == '--all'
  latest = Dir.glob(File.join(schemas, '*.json')).map { |f| Integer(File.basename(f, '.json')) }.max
  abort 'Missing library schemas' unless latest && latest > 3
  (3...latest).each do |version|
    exit 1 unless system(RbConfig.ruby, __FILE__, version.to_s)
  end
  exit
end

from_version = Integer(ARGV.fetch(0, '3'))
to_version = from_version + 1
before = JSON.parse(File.read(File.join(schemas, "#{from_version}.json"))).fetch('database')
after = JSON.parse(File.read(File.join(schemas, "#{to_version}.json"))).fetch('database')
source = File.read(File.join(root, 'core/database/src/main/kotlin/com/shadow/media/database/ShadowMediaDatabase.kt'))
body = source.partition("val MIGRATION_#{from_version}_#{to_version} =").last.split(/(?:private )?val MIGRATION_/, 2).first.to_s
migration = body.scan(/db\.execSQL\(\s*(?:"""(.*?)"""|"([^"]+)")\s*\)/m).map { |block, line| block || line }
abort 'Unsupported SQL statement in migration' unless migration.size == body.scan(/db\.execSQL\(/).size
abort 'No migration statements found' if migration.empty?

def schema_sql(database)
  database.fetch('entities').flat_map do |entity|
    ([entity.fetch('createSql')] + entity.fetch('indices', []).map { |index| index.fetch('createSql') })
      .map { |sql| sql.gsub('${TABLE_NAME}', entity.fetch('tableName')) }
  end.join(";\n") + ";\n"
end

def query(sql, suffix)
  output, errors, status = Open3.capture3('sqlite3', '-json', ':memory:', stdin_data: sql + suffix)
  abort errors unless status.success?
  output.strip.empty? ? [] : JSON.parse(output)
end

# Seed every legacy table to verify data as well as shape across the additive migration.
seed = before.fetch('entities').map do |entity|
  names = entity.fetch('fields').map { |field| "`#{field.fetch('columnName')}`" }
  values = entity.fetch('fields').map do |field|
    case field.fetch('affinity')
    when 'INTEGER' then '1'
    when 'REAL' then '0.25'
    when 'BLOB' then "X'01'"
    else "'legacy'"
    end
  end
  "INSERT INTO `#{entity.fetch('tableName')}` (#{names.join(',')}) VALUES (#{values.join(',')});"
end.join("\n")
legacy = schema_sql(before) + seed
upgraded = legacy + migration.join(";\n") + ";\n"
fresh = schema_sql(after)
columns = 'SELECT m.name AS tab, p.name, p.type, p."notnull", p.dflt_value, p.pk FROM sqlite_master m JOIN pragma_table_info(m.name) p WHERE m.type="table" ORDER BY m.name,p.cid;'
indices = 'SELECT m.name AS tab, i.name AS idx, i."unique", c.name AS col FROM sqlite_master m JOIN pragma_index_list(m.name) i JOIN pragma_index_info(i.name) c WHERE m.type="table" AND i.origin="c" ORDER BY m.name,i.name,c.seqno;'
abort 'Column mismatch after migration' unless query(upgraded, columns) == query(fresh, columns)
abort 'Index mismatch after migration' unless query(upgraded, indices) == query(fresh, indices)

# Every legacy table keeps its exact exported schema; the migration adds, never replaces.
before.fetch('entities').each do |entity|
  retained = after.fetch('entities').find { |candidate| candidate['tableName'] == entity['tableName'] }
  abort "Legacy schema changed: #{entity['tableName']}" unless retained == entity
  select = "SELECT * FROM `#{entity.fetch('tableName')}`;"
  abort "Legacy data changed: #{entity['tableName']}" unless query(legacy, select) == query(upgraded, select)
end
foreign_keys = 'SELECT m.name AS tab, f.* FROM sqlite_master m JOIN pragma_foreign_key_list(m.name) f WHERE m.type="table" ORDER BY m.name,f.id,f.seq;'
abort 'Foreign key mismatch after migration' unless query(upgraded, foreign_keys) == query(fresh, foreign_keys)
puts "PASS: v#{from_version} + migration matches fresh v#{to_version} columns/indices/foreign keys; all legacy entities retained."
