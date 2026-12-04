-- A starter catalog of well-known practice problems. Admins can add more through the import API.
CREATE TEMP TABLE seed (slug TEXT, title TEXT, difficulty TEXT, topics TEXT);

INSERT INTO seed VALUES
('two-sum', 'Two Sum', 'EASY', 'array,hash-table'),
('valid-parentheses', 'Valid Parentheses', 'EASY', 'stack,string'),
('merge-two-sorted-lists', 'Merge Two Sorted Lists', 'EASY', 'linked-list'),
('best-time-to-buy-and-sell-stock', 'Best Time to Buy and Sell Stock', 'EASY', 'array,dynamic-programming'),
('valid-anagram', 'Valid Anagram', 'EASY', 'hash-table,string'),
('binary-search', 'Binary Search', 'EASY', 'binary-search,array'),
('climbing-stairs', 'Climbing Stairs', 'EASY', 'dynamic-programming'),
('reverse-linked-list', 'Reverse Linked List', 'EASY', 'linked-list'),
('maximum-depth-of-binary-tree', 'Maximum Depth of Binary Tree', 'EASY', 'tree,dfs'),
('invert-binary-tree', 'Invert Binary Tree', 'EASY', 'tree,dfs'),
('linked-list-cycle', 'Linked List Cycle', 'EASY', 'linked-list,two-pointers'),
('contains-duplicate', 'Contains Duplicate', 'EASY', 'array,hash-table'),
('first-bad-version', 'First Bad Version', 'EASY', 'binary-search'),
('valid-palindrome', 'Valid Palindrome', 'EASY', 'two-pointers,string'),
('add-two-numbers', 'Add Two Numbers', 'MEDIUM', 'linked-list,math'),
('longest-substring-without-repeating-characters', 'Longest Substring Without Repeating Characters', 'MEDIUM', 'sliding-window,hash-table,string'),
('3sum', '3Sum', 'MEDIUM', 'array,two-pointers'),
('container-with-most-water', 'Container With Most Water', 'MEDIUM', 'array,two-pointers'),
('group-anagrams', 'Group Anagrams', 'MEDIUM', 'hash-table,string'),
('top-k-frequent-elements', 'Top K Frequent Elements', 'MEDIUM', 'hash-table,heap'),
('product-of-array-except-self', 'Product of Array Except Self', 'MEDIUM', 'array'),
('search-in-rotated-sorted-array', 'Search in Rotated Sorted Array', 'MEDIUM', 'binary-search,array'),
('find-minimum-in-rotated-sorted-array', 'Find Minimum in Rotated Sorted Array', 'MEDIUM', 'binary-search,array'),
('koko-eating-bananas', 'Koko Eating Bananas', 'MEDIUM', 'binary-search'),
('number-of-islands', 'Number of Islands', 'MEDIUM', 'graph,dfs,bfs'),
('course-schedule', 'Course Schedule', 'MEDIUM', 'graph,topological-sort'),
('clone-graph', 'Clone Graph', 'MEDIUM', 'graph,dfs,bfs'),
('coin-change', 'Coin Change', 'MEDIUM', 'dynamic-programming'),
('longest-increasing-subsequence', 'Longest Increasing Subsequence', 'MEDIUM', 'dynamic-programming,binary-search'),
('house-robber', 'House Robber', 'MEDIUM', 'dynamic-programming'),
('validate-binary-search-tree', 'Validate Binary Search Tree', 'MEDIUM', 'tree,dfs'),
('binary-tree-level-order-traversal', 'Binary Tree Level Order Traversal', 'MEDIUM', 'tree,bfs'),
('kth-largest-element-in-an-array', 'Kth Largest Element in an Array', 'MEDIUM', 'heap,array'),
('daily-temperatures', 'Daily Temperatures', 'MEDIUM', 'stack,array'),
('lru-cache', 'LRU Cache', 'MEDIUM', 'design,hash-table,linked-list'),
('implement-trie-prefix-tree', 'Implement Trie (Prefix Tree)', 'MEDIUM', 'trie,design'),
('word-search', 'Word Search', 'MEDIUM', 'backtracking'),
('subsets', 'Subsets', 'MEDIUM', 'backtracking'),
('permutations', 'Permutations', 'MEDIUM', 'backtracking'),
('merge-intervals', 'Merge Intervals', 'MEDIUM', 'array,sorting'),
('median-of-two-sorted-arrays', 'Median of Two Sorted Arrays', 'HARD', 'binary-search,array'),
('trapping-rain-water', 'Trapping Rain Water', 'HARD', 'two-pointers,stack,array'),
('merge-k-sorted-lists', 'Merge k Sorted Lists', 'HARD', 'linked-list,heap'),
('minimum-window-substring', 'Minimum Window Substring', 'HARD', 'sliding-window,hash-table,string'),
('word-ladder', 'Word Ladder', 'HARD', 'graph,bfs'),
('serialize-and-deserialize-binary-tree', 'Serialize and Deserialize Binary Tree', 'HARD', 'tree,design'),
('find-median-from-data-stream', 'Find Median from Data Stream', 'HARD', 'heap,design'),
('largest-rectangle-in-histogram', 'Largest Rectangle in Histogram', 'HARD', 'stack,array'),
('n-queens', 'N-Queens', 'HARD', 'backtracking'),
('edit-distance', 'Edit Distance', 'HARD', 'dynamic-programming,string');

INSERT INTO problem (slug, title, difficulty, url)
SELECT slug, title, difficulty, 'https://leetcode.com/problems/' || slug || '/' FROM seed;

INSERT INTO problem_topic (problem_id, topic)
SELECT p.id, trim(t.topic)
FROM seed s
JOIN problem p ON p.slug = s.slug
CROSS JOIN LATERAL unnest(string_to_array(s.topics, ',')) AS t(topic);

DROP TABLE seed;
