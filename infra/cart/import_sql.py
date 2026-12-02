"""Convert a cart export on stdin into transactional SQL for the flour_cart schema."""
import sys


def number(value, minimum=1, maximum=2**63 - 1):
    result = int(value)
    if str(result) != value or not minimum <= result <= maximum:
        raise ValueError("Invalid cart export value")
    return result


def convert(source, output):
    def sql(statement):
        print(statement, file=output)

    sql("USE flour_cart;")
    sql("CREATE TEMPORARY TABLE src_owner LIKE cart_owner;")
    sql("CREATE TEMPORARY TABLE src_item LIKE cart_item;")
    sql("CREATE TEMPORARY TABLE assertion (valid TINYINT CHECK (valid=1));")
    counts = [0, 0]
    footer = None
    for line in source:
        fields = line.lstrip("\ufeff").rstrip("\r\n").split("\t")
        if footer is not None:
            raise ValueError("Unexpected data after export totals")
        if fields[0] == "owner" and len(fields) == 2:
            sql(f"INSERT INTO src_owner VALUES ({number(fields[1])});")
            counts[0] += 1
        elif fields[0] == "item" and len(fields) == 4:
            user, sku = map(number, fields[1:3])
            sql(f"INSERT INTO src_item VALUES ({user},{sku},{number(fields[3], 1, 100)});")
            counts[1] += 1
        elif fields[0] == "end" and len(fields) == 3:
            footer = [number(value, 0) for value in fields[1:]]
        else:
            raise ValueError("Invalid cart export record")
    if footer != counts:
        raise ValueError("Export truncated or counts differ")
    sql("START TRANSACTION;")
    sql("INSERT INTO assertion SELECT NOT EXISTS (SELECT 1 FROM cart_deduction);")
    sql("INSERT INTO cart_owner SELECT s.* FROM src_owner s LEFT JOIN cart_owner t USING(user_id) WHERE t.user_id IS NULL;")
    sql("INSERT INTO cart_item SELECT s.* FROM src_item s LEFT JOIN cart_item t USING(user_id,sku_id) WHERE t.sku_id IS NULL;")
    sql("INSERT INTO assertion SELECT (SELECT COUNT(*) FROM cart_owner)=(SELECT COUNT(*) FROM src_owner);")
    sql("INSERT INTO assertion SELECT (SELECT COUNT(*) FROM cart_item)=(SELECT COUNT(*) FROM src_item);")
    sql("INSERT INTO assertion SELECT NOT EXISTS "
        "(SELECT 1 FROM src_item s JOIN cart_item t USING(user_id,sku_id) WHERE s.quantity<>t.quantity);")
    sql("COMMIT;")
    sql("SELECT COUNT(*) AS migrated_items, COALESCE(SUM(quantity),0) AS bags FROM cart_item;")


if __name__ == "__main__":
    convert(sys.stdin, sys.stdout)
