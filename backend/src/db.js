import pg from 'pg';

const { Pool } = pg;

export function createDb(databaseUrl) {
  const pool = new Pool({
    connectionString: databaseUrl,
    max: 10,
    idleTimeoutMillis: 30_000,
    connectionTimeoutMillis: 5_000,
  });
  // Do not let an idle client error crash the process.
  pool.on('error', (err) => {
    console.error('[pocketfinder] idle postgres client error:', err.message);
  });

  return {
    pool,
    query: (text, params) => pool.query(text, params),
    async one(text, params) {
      const result = await pool.query(text, params);
      return result.rows[0] ?? null;
    },
    async tx(fn) {
      const client = await pool.connect();
      try {
        await client.query('BEGIN');
        const result = await fn(client);
        await client.query('COMMIT');
        return result;
      } catch (err) {
        try {
          await client.query('ROLLBACK');
        } catch {
          /* connection already broken */
        }
        throw err;
      } finally {
        client.release();
      }
    },
    close: () => pool.end(),
  };
}
