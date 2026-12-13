"""Two interleaved psql sessions (A, B) against the compose DB; prints the transcript in docs/isolation.md.
Run after `docker compose up` and the smoke-test users/wallets (wallet 4 = Asha, 5 = Rahul):
    python scripts/isolation_lab.py .
"""
import subprocess, threading, time, sys, os

os.environ["MSYS_NO_PATHCONV"] = "1"
CWD = sys.argv[1]


class Session:
    def __init__(self, name):
        self.name = name
        self.p = subprocess.Popen(
            ["docker", "compose", "exec", "-T", "db", "psql", "-X", "-q", "-U", "wallet", "-d", "wallet",
             "-P", "pager=off", "-P", "footer=off"],
            cwd=CWD, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, bufsize=1)
        self.buf = []
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        for line in self.p.stdout:
            self.buf.append(line.rstrip("\n"))

    def run(self, sql, wait=0.8):
        self.buf.clear()
        self.p.stdin.write(sql + "\n")
        self.p.stdin.flush()
        time.sleep(wait)
        print(f"{self.name}=> {sql}")
        for l in self.buf:
            if l.strip():
                print(f"      {l}")


A, B = Session("A"), Session("B")
time.sleep(1.5)
W = 4  # Asha's wallet from the smoke test (owner user 1); W2 = 5 is Rahul's


def case(title):
    print(f"\n### {title}\n")


case("1. READ COMMITTED (Postgres default)")
A.run("BEGIN;")
A.run(f"SELECT id, balance FROM accounts WHERE id = {W};")
B.run(f"UPDATE accounts SET balance = balance + 100 WHERE id = {W};  -- autocommit")
A.run(f"SELECT id, balance FROM accounts WHERE id = {W};")
A.run("COMMIT;")

case("2. REPEATABLE READ")
A.run("BEGIN ISOLATION LEVEL REPEATABLE READ;")
A.run(f"SELECT id, balance FROM accounts WHERE id = {W};")
B.run(f"UPDATE accounts SET balance = balance + 100 WHERE id = {W};  -- autocommit")
A.run(f"SELECT id, balance FROM accounts WHERE id = {W};")
A.run(f"UPDATE accounts SET balance = balance - 1 WHERE id = {W};")
A.run("ROLLBACK;")

case("3. SERIALIZABLE: two sessions read, then write based on what they read (write skew)")
A.run("BEGIN ISOLATION LEVEL SERIALIZABLE;")
B.run("BEGIN ISOLATION LEVEL SERIALIZABLE;")
A.run(f"SELECT sum(balance) FROM accounts WHERE id IN ({W}, 5);")
B.run(f"SELECT sum(balance) FROM accounts WHERE id IN ({W}, 5);")
A.run(f"UPDATE accounts SET balance = balance - 100 WHERE id = {W};")
B.run("UPDATE accounts SET balance = balance - 100 WHERE id = 5;")
A.run("COMMIT;")
B.run("COMMIT;", wait=1.5)

case("4. REPEATABLE READ with a join")
A.run("BEGIN ISOLATION LEVEL REPEATABLE READ;")
A.run(f"SELECT a.id, a.balance, u.name FROM accounts a JOIN users u ON u.id = a.user_id WHERE a.id = {W};")
B.run(f"UPDATE accounts SET balance = balance + 100 WHERE id = {W};  -- autocommit")
B.run("UPDATE users SET name = 'Asha V. (renamed)' WHERE id = 1;  -- autocommit")
A.run(f"SELECT a.id, a.balance, u.name FROM accounts a JOIN users u ON u.id = a.user_id WHERE a.id = {W};")
A.run("COMMIT;")
A.run(f"SELECT a.id, a.balance, u.name FROM accounts a JOIN users u ON u.id = a.user_id WHERE a.id = {W};")

case("Cleanup (put the lab's +300 / -100 back so the books still reconcile)")
B.run(f"UPDATE accounts SET balance = balance - 200 WHERE id = {W};")
B.run("UPDATE users SET name = 'Asha Verma' WHERE id = 1;")
A.p.stdin.close(); B.p.stdin.close()
