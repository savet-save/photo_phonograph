import { execFileSync } from 'node:child_process';

const [repositoryUrl, tag, revision = 'HEAD'] = process.argv.slice(2);
const readme = execFileSync('git', ['show', `${revision}:README.md`], { encoding: 'utf8' });

// Release descriptions need repository URLs for links that are relative in the README.
const notes = readme.replace(/\]\(((?:\.\/)?[\w-][\w./-]*)(#[\w-]+)?\)/g, (_, path, anchor = '') => {
  const page = path.endsWith('/') ? 'tree' : 'blob';
  const file = path.replace(/^\.\//, '');
  return `](${repositoryUrl}/${page}/${tag}/${file}${anchor})`;
});

process.stdout.write(notes);
