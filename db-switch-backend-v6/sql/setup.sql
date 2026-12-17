-- Optional. The app creates prod_a automatically (createDatabaseIfNotExist=true).
-- MongoDB creates prod_b by itself on first write.
CREATE DATABASE IF NOT EXISTS prod_a CHARACTER SET utf8mb4;
