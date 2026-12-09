import Link from 'next/link';
import {Text} from '@/components/locale';
export default function NotFound(){return <section className="empty"><h1><Text>Không tìm thấy màn hình</Text></h1><Link href="/" className="button primary"><Text>Hôm nay</Text></Link></section>;}
