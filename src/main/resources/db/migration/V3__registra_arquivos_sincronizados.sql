-- A conta é a proprietária imutável do mapeamento. Removê-lo libera somente
-- o inventário. Limpar o histórico de transferências não afeta estas tabelas.
CREATE TABLE synced_files (
    mapping_id INTEGER NOT NULL REFERENCES folder_mappings(id) ON DELETE CASCADE,
    drive_file_id VARCHAR(100) NOT NULL,
    relative_path TEXT NOT NULL,
    remote_modified_ms BIGINT NOT NULL,
    local_modified_ms BIGINT NOT NULL,
    local_size BIGINT NOT NULL CHECK (local_size >= 0),
    PRIMARY KEY (mapping_id, drive_file_id),
    UNIQUE (mapping_id, relative_path)
);

-- Cada conversão tem seu próprio destino e sua última versão concluída.
-- As datas usam milissegundos desde a época Unix, como o cliente Drive.
CREATE TABLE exported_files (
    mapping_id INTEGER NOT NULL REFERENCES folder_mappings(id) ON DELETE CASCADE,
    drive_file_id VARCHAR(100) NOT NULL,
    export_mime_type TEXT NOT NULL,
    relative_path TEXT NOT NULL,
    remote_modified_ms BIGINT NOT NULL,
    local_modified_ms BIGINT NOT NULL,
    local_size BIGINT NOT NULL CHECK (local_size >= 0),
    PRIMARY KEY (mapping_id, drive_file_id, export_mime_type),
    UNIQUE (mapping_id, relative_path)
);
