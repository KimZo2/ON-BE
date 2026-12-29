import unittest

from harness import branch_parts, check_paths, check_pr, check_title


class HarnessTests(unittest.TestCase):
    body = "Refs #12\n\n## 검증 결과\n- [x] 방 조회 응답 200 확인"

    def test_valid(self):
        tag, number = branch_parts("fix/12")
        check_title("[#12]; fix: 중복 입장 처리", number, tag)
        check_pr("develop", self.body, number)
        check_paths(["on-fe/.env.example", "src/main/resources/application-local.yml"])

    def test_branch(self):
        for name in ("main", "develop", "feat/#12", "fix/0", "fix/12-extra"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                branch_parts(name)

    def test_number_and_type(self):
        for title in ("[#120]; fix: 입장", "[#12]; docs: 입장", "fix: 입장", "[#12]; fix: "):
            with self.subTest(title=title), self.assertRaises(ValueError):
                check_title(title, "12", "fix")

    def test_pr_base(self):
        with self.assertRaises(ValueError):
            check_pr("main", self.body, "12")

    def test_issue_link_and_proof(self):
        for body in (self.body.replace("#12", "#121"), self.body.replace("[x]", "[ ]")):
            with self.assertRaises(ValueError):
                check_pr("develop", body, "12")

    def test_local_files(self):
        for path in ("local.env", "on-fe/.env.local", "key.pem", "src/main/resources/application.yml"):
            with self.subTest(path=path), self.assertRaises(ValueError):
                check_paths([path])
